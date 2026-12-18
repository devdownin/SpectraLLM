package fr.spectra.cleaning;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Authentification Entra ID par certificat. Clés créées à l'exécution : aucune n'est versionnée. */
class EntraCertificateTest {

    private record Identity(X509Certificate certificate, String certificatePem, String keyPem) {
        String pem() {
            return keyPem + certificatePem;
        }
    }

    private static final String SITE = "https://contoso.sharepoint.com/sites/qualite";

    @TempDir
    static Path dir;
    private static Identity app;
    private static Identity other;

    @BeforeAll
    static void identities() throws Exception {
        app = identity("app");
        other = identity("other");
    }

    @Test
    void connection_sendsASignedAssertion_andNeverTheCertificateItself() throws Exception {
        Path file = Files.writeString(dir.resolve("app.pem"), other.certificatePem() + app.pem());
        for (String value : List.of(file.toString(), app.pem(), app.pem().replace("\n", "\\n"),
                Base64.getEncoder().encodeToString(app.pem().getBytes(StandardCharsets.US_ASCII)))) {
            try (MockWebServer server = new MockWebServer()) {
                server.enqueue(new MockResponse().setBody("{\"access_token\":\"tok\",\"expires_in\":3600}"));
                server.enqueue(new MockResponse().setBody("{\"id\":\"site-1\"}"));
                server.enqueue(new MockResponse().setBody("{\"value\":[{\"id\":\"drive-1\"}]}"));
                server.start();

                var result = source(server, Map.of("CERT", value), null).testConnection("m365", SITE);
                assertThat(result.status()).as(result.message()).isEqualTo("OK");

                var request = server.takeRequest();
                String body = request.getBody().readUtf8();
                assertThat(body).doesNotContain("client_secret").doesNotContain("PRIVATE");
                Map<String, String> form = form(body);
                assertThat(form).containsEntry("grant_type", "client_credentials")
                        .containsEntry("client_id", "client-1")
                        .containsEntry("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
                assertAssertion(form.get("client_assertion"), request.getRequestUrl().toString());
            }
        }
    }

    @Test
    void clientSecret_keepsPriority_andStillWorks() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(401));
            server.start();
            source(server, Map.of("SECRET", "s3cret", "CERT", app.pem()), "SECRET").testConnection("m365", SITE);
            assertThat(form(server.takeRequest().getBody().readUtf8()))
                    .containsEntry("client_secret", "s3cret").doesNotContainKey("client_assertion");
        }
    }

    @Test
    void unusableCertificates_areExplained_withoutQuotingTheValue() throws Exception {
        Instant now = Instant.now();
        assertInvalid(other.keyPem() + app.certificatePem(), now, "ne correspond pas");
        assertInvalid(app.certificatePem(), now, "clé privée");
        assertInvalid(app.pem(), now.plus(Duration.ofDays(400)), "pas valide à cette date");
        assertInvalid(app.pem().replace("PRIVATE KEY", "ENCRYPTED PRIVATE KEY"), now, "mot de passe");
        assertInvalid(app.pem().replace("PRIVATE KEY", "RSA PRIVATE KEY"), now, "PKCS#8");
        assertInvalid("/absent/valeur-confidentielle.pem", now, "introuvable");

        // Le bouton « Tester la connexion » montre la cause, et rien ne part vers Entra ID.
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            var result = source(server, Map.of("CERT", app.certificatePem()), null).testConnection("m365", SITE);
            assertThat(result.status()).isEqualTo("INVALID_CREDENTIALS");
            assertThat(result.message()).contains("BEGIN PRIVATE KEY");
            assertThat(server.getRequestCount()).isZero();
        }
    }

    private static void assertInvalid(String value, Instant now, String reason) {
        assertThatThrownBy(() -> EntraCertificate.load(value, now))
                .isInstanceOf(EntraCertificate.InvalidCertificateException.class)
                .hasMessageContaining(reason)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("confidentielle").doesNotContain("MII"));
    }

    private static void assertAssertion(String jwt, String tokenUrl) throws Exception {
        String[] parts = jwt.split("\\.");
        JsonNode header = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(parts[0]));
        JsonNode claims = new ObjectMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
        assertThat(header.get("alg").asText()).isEqualTo("PS256");
        assertThat(Base64.getUrlDecoder().decode(header.get("x5t#S256").asText())).isEqualTo(
                MessageDigest.getInstance("SHA-256").digest(app.certificate().getEncoded()));
        assertThat(claims.get("aud").asText()).isEqualTo(tokenUrl);
        assertThat(claims.get("iss").asText()).isEqualTo("client-1");
        assertThat(claims.get("sub").asText()).isEqualTo("client-1");
        assertThat(claims.get("jti").asText()).isNotBlank();
        assertThat(claims.get("exp").asLong() - claims.get("nbf").asLong()).isEqualTo(300);

        Signature signature = Signature.getInstance("RSASSA-PSS");
        signature.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
        signature.initVerify(app.certificate().getPublicKey());
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(signature.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    private static SharePointCleaningSource source(MockWebServer server, Map<String, String> env, String secretEnv) {
        var connection = new CleaningProperties.SharePointConnectionConfig();
        connection.setId("m365");
        connection.setTenantId("tenant-1");
        connection.setClientId("client-1");
        connection.setSecretEnv(secretEnv);
        connection.setCertificateEnv("CERT");
        connection.setSites(List.of(new CleaningProperties.SharePointSiteConfig(SITE, "Qualité")));
        var properties = new CleaningProperties();
        var sharepoint = new CleaningProperties.SharePointProperties();
        sharepoint.setEnabled(true);
        sharepoint.setGraphBaseUrl(server.url("/graph").toString());
        sharepoint.setTokenEndpointTemplate(server.url("/").toString() + "{tenantId}/oauth2/v2.0/token");
        sharepoint.setConnections(List.of(connection));
        properties.setSharepoint(sharepoint);
        var source = new SharePointCleaningSource(properties);
        source.setEnvResolverForTests(env::get);
        return source;
    }

    private static Map<String, String> form(String body) {
        return Arrays.stream(body.split("&")).map(pair -> pair.split("=", 2)).collect(Collectors.toMap(
                pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
    }

    private static Identity identity(String name) throws Exception {
        Path store = dir.resolve(name + ".p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", name, "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
                "-dname", "CN=" + name, "-storetype", "PKCS12", "-keystore", store.toString(),
                "-storepass", "changeit").redirectErrorStream(true).start();
        String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(keytool.waitFor()).as(output).isZero();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        X509Certificate certificate = (X509Certificate) keys.getCertificate(name);
        return new Identity(certificate, pem("CERTIFICATE", certificate.getEncoded()),
                pem("PRIVATE KEY", keys.getKey(name, "changeit".toCharArray()).getEncoded()));
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }
}
