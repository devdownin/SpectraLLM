package fr.spectra.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sessions de l'interface web, ouvertes en présentant la clé API une fois.
 *
 * <p>Le navigateur ne garde que le jeton, dans un cookie {@code HttpOnly} : aucun script n'y accède,
 * et la clé n'est stockée nulle part côté client. La durée est fixe, sans prolongation. Les sessions
 * vivent en mémoire : un redémarrage de l'API demande de se reconnecter.</p>
 */
@Service
public class UiSessionService {

    public static final String COOKIE_NAME = "SPECTRA_UI_SESSION";
    static final int MAX_SESSIONS = 1_000;

    private final SecureRandom random = new SecureRandom();
    /** Durée identique pour toutes : l'ordre d'insertion est aussi celui d'expiration. */
    private final Map<String, Instant> sessions = new LinkedHashMap<>();
    private final long ttlSeconds;
    private final Clock clock;

    @Autowired
    public UiSessionService(@Value("${spectra.auth.ui-session-ttl-seconds:43200}") long ttlSeconds) {
        this(ttlSeconds, Clock.systemUTC());
    }

    UiSessionService(long ttlSeconds, Clock clock) {
        this.ttlSeconds = Math.max(60L, ttlSeconds);
        this.clock = clock;
    }

    public long ttlSeconds() {
        return ttlSeconds;
    }

    public synchronized String open() {
        Instant now = clock.instant();
        sessions.values().removeIf(expiry -> !now.isBefore(expiry));
        while (sessions.size() >= MAX_SESSIONS) {
            sessions.remove(sessions.keySet().iterator().next());
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        sessions.put(token, now.plusSeconds(ttlSeconds));
        return token;
    }

    public synchronized boolean isValid(String token) {
        if (token == null) return false;
        Instant expiry = sessions.get(token);
        return expiry != null && clock.instant().isBefore(expiry);
    }

    public synchronized void close(String token) {
        if (token != null) sessions.remove(token);
    }
}
