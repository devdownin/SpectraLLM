package fr.spectra.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Émission et validation de jetons opaques à durée de vie courte pour les flux SSE
 * ({@code ?sseToken=}) et les cookies de session {@code HttpOnly} ({@code SPECTRA_SSE_SESSION}).
 *
 * <p>Permet à {@code EventSource} (qui ne peut pas poser d'en-tête {@code X-API-Key}) de
 * s'authentifier sans jamais placer la clé API longue durée dans une URL ou un journal d'accès.</p>
 */
@Service
public class SseAuthService {

    public static final String SESSION_COOKIE_NAME = "SPECTRA_SSE_SESSION";
    public static final String SHORT_TOKEN_PARAM = "sseToken";
    private static final int MAX_ENTRIES = 2_000;

    public record IssuedToken(String token, long expiresInSeconds) {}

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Instant> shortTokens = new ConcurrentHashMap<>();
    private final Map<String, Instant> sessionTokens = new ConcurrentHashMap<>();
    private final long shortTokenTtlSeconds;
    private final long sessionTtlSeconds;

    public SseAuthService(
            @Value("${spectra.auth.sse-token-ttl-seconds:60}") long shortTokenTtlSeconds,
            @Value("${spectra.auth.sse-session-ttl-seconds:900}") long sessionTtlSeconds) {
        this.shortTokenTtlSeconds = Math.max(5L, shortTokenTtlSeconds);
        this.sessionTtlSeconds = Math.max(30L, sessionTtlSeconds);
    }

    public IssuedToken issueShortToken() {
        evictExpired(shortTokens);
        String token = generateToken();
        shortTokens.put(token, Instant.now().plusSeconds(shortTokenTtlSeconds));
        return new IssuedToken(token, shortTokenTtlSeconds);
    }

    public IssuedToken issueSessionCookie() {
        evictExpired(sessionTokens);
        String token = generateToken();
        sessionTokens.put(token, Instant.now().plusSeconds(sessionTtlSeconds));
        return new IssuedToken(token, sessionTtlSeconds);
    }

    public boolean isValidShortToken(String token) {
        return validate(shortTokens, token);
    }

    public boolean isValidSession(String token) {
        return validate(sessionTokens, token);
    }

    public void revokeSession(String token) {
        if (token != null && !token.isBlank()) {
            sessionTokens.remove(token);
        }
    }

    private boolean validate(Map<String, Instant> store, String token) {
        if (token == null || token.isBlank()) return false;
        Instant expiresAt = store.get(token);
        if (expiresAt == null) return false;
        if (Instant.now().isAfter(expiresAt)) {
            store.remove(token, expiresAt);
            return false;
        }
        return true;
    }

    private void evictExpired(Map<String, Instant> store) {
        Instant now = Instant.now();
        store.entrySet().removeIf(e -> now.isAfter(e.getValue()));
        if (store.size() >= MAX_ENTRIES) {
            store.clear();
        }
    }

    private String generateToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
