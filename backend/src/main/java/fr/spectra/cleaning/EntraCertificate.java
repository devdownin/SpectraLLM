package fr.spectra.cleaning;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.PSSParameterSpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Certificat d'application Entra ID : prouve l'identité du client par une assertion signée (JWT PS256),
 * la clé privée ne quittant jamais le serveur.
 *
 * <p>Les messages d'erreur disent quoi corriger sans citer la valeur reçue : elle contient la clé.</p>
 */
final class EntraCertificate {

    /** Configuration locale inutilisable, à distinguer d'un refus prononcé par Entra ID. */
    static final class InvalidCertificateException extends IllegalStateException {
        InvalidCertificateException(String message) {
            super(message);
        }
    }

    private static final long ASSERTION_LIFETIME_SECONDS = 300;
    private static final Pattern PEM_BLOCK = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final X509Certificate certificate;
    private final RSAPrivateKey privateKey;

    private EntraCertificate(X509Certificate certificate, RSAPrivateKey privateKey) {
        this.certificate = certificate;
        this.privateKey = privateKey;
    }

    /** @param value chemin d'un fichier PEM, contenu PEM, ou contenu PEM encodé en Base64 */
    static EntraCertificate load(String value, Instant now) {
        String pem = readPem(value.trim());
        RSAPrivateKey key = null;
        List<X509Certificate> certificates = new ArrayList<>();
        Matcher blocks = PEM_BLOCK.matcher(pem);
        while (blocks.find()) {
            switch (blocks.group(1)) {
                case "PRIVATE KEY" -> key = parseKey(decode(blocks.group(2)));
                case "CERTIFICATE" -> certificates.add(parseCertificate(decode(blocks.group(2))));
                case "ENCRYPTED PRIVATE KEY" -> throw new InvalidCertificateException(
                        "La clé privée du certificat Entra ID est protégée par un mot de passe : "
                                + "exportez-la sans mot de passe (openssl pkcs8 -topk8 -nocrypt).");
                case "RSA PRIVATE KEY" -> throw new InvalidCertificateException(
                        "La clé privée du certificat Entra ID est au format PKCS#1 : "
                                + "convertissez-la en PKCS#8 (openssl pkcs8 -topk8 -nocrypt).");
                default -> { /* paramètres ou attributs sans usage ici */ }
            }
        }
        if (key == null || certificates.isEmpty()) {
            throw new InvalidCertificateException("Le PEM du certificat Entra ID doit contenir la clé privée "
                    + "(BEGIN PRIVATE KEY) et le certificat (BEGIN CERTIFICATE).");
        }
        RSAPrivateKey privateKey = key;
        // Un PEM peut porter toute la chaîne : seul le certificat de cette clé identifie l'application.
        X509Certificate certificate = certificates.stream()
                .filter(c -> c.getPublicKey() instanceof RSAPublicKey pub && pub.getModulus().equals(privateKey.getModulus()))
                .findFirst()
                .orElseThrow(() -> new InvalidCertificateException(
                        "La clé privée ne correspond pas au certificat Entra ID fourni."));
        try {
            certificate.checkValidity(Date.from(now));
        } catch (CertificateException e) {
            throw new InvalidCertificateException("Le certificat Entra ID n'est pas valide à cette date (du "
                    + certificate.getNotBefore().toInstant() + " au " + certificate.getNotAfter().toInstant() + ").");
        }
        return new EntraCertificate(certificate, privateKey);
    }

    /** Assertion JWT à usage unique, acceptée par Entra ID à la place du secret client. */
    String clientAssertion(String clientId, String tokenUrl, Instant now) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "PS256");
        header.put("typ", "JWT");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("aud", tokenUrl);
        claims.put("iss", clientId);
        claims.put("sub", clientId);
        claims.put("jti", UUID.randomUUID().toString());
        claims.put("iat", now.getEpochSecond());
        claims.put("nbf", now.getEpochSecond());
        claims.put("exp", now.getEpochSecond() + ASSERTION_LIFETIME_SECONDS);
        try {
            header.put("x5t#S256", BASE64_URL.encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded())));
            String signed = BASE64_URL.encodeToString(JSON.writeValueAsBytes(header)) + "."
                    + BASE64_URL.encodeToString(JSON.writeValueAsBytes(claims));
            Signature signature = Signature.getInstance("RSASSA-PSS");
            signature.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
            signature.initSign(privateKey);
            signature.update(signed.getBytes(StandardCharsets.US_ASCII));
            return signed + "." + BASE64_URL.encodeToString(signature.sign());
        } catch (GeneralSecurityException | JsonProcessingException e) {
            throw new InvalidCertificateException("Signature par le certificat Entra ID impossible ("
                    + e.getClass().getSimpleName() + ").");
        }
    }

    private static String readPem(String value) {
        if (value.contains("-----BEGIN ")) {
            return value.replace("\\n", "\n"); // .env sur une seule ligne
        }
        try {
            Path file = Path.of(value);
            if (Files.isRegularFile(file)) return Files.readString(file);
        } catch (InvalidPathException e) {
            // Pas un chemin : contenu en Base64.
        } catch (IOException e) {
            throw new InvalidCertificateException("Le fichier du certificat Entra ID existe mais n'est pas lisible "
                    + "par l'utilisateur de Spectra.");
        }
        try {
            String decoded = new String(Base64.getMimeDecoder().decode(value), StandardCharsets.US_ASCII);
            if (decoded.contains("-----BEGIN ")) return decoded;
        } catch (IllegalArgumentException e) {
            // Même erreur que ci-dessous.
        }
        throw new InvalidCertificateException("Certificat Entra ID introuvable : la variable doit contenir "
                + "le chemin d'un fichier PEM, vu du serveur, ou le PEM lui-même, en clair ou en Base64.");
    }

    private static byte[] decode(String body) {
        try {
            return Base64.getMimeDecoder().decode(body.trim());
        } catch (IllegalArgumentException e) {
            throw new InvalidCertificateException("Le PEM du certificat Entra ID est abîmé (Base64 invalide).");
        }
    }

    private static RSAPrivateKey parseKey(byte[] der) {
        try {
            return (RSAPrivateKey) KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException e) {
            throw new InvalidCertificateException("La clé privée du certificat Entra ID doit être une clé RSA valide.");
        }
    }

    private static X509Certificate parseCertificate(byte[] der) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
        } catch (CertificateException e) {
            throw new InvalidCertificateException("Le certificat Entra ID n'est pas un certificat X.509 valide.");
        }
    }
}
