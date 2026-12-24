package fr.spectra.controller;

import fr.spectra.config.ApiKeyFilter;
import fr.spectra.config.SseAuthService;
import fr.spectra.config.UiSessionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Émission et révocation de session SSE authentifiée (cookie {@code HttpOnly} + jeton court),
 * évitant d'exposer {@code SPECTRA_API_KEY} dans les URLs {@code EventSource}.
 */
@RestController
@RequestMapping("/api/auth")
@Tag(name = "Authentification SSE", description = "Session HttpOnly et jeton court pour les flux EventSource")
public class AuthController {

    private final SseAuthService sseAuthService;
    private final UiSessionService uiSessions;
    private final ApiKeyFilter apiKeyFilter;

    public AuthController(SseAuthService sseAuthService, UiSessionService uiSessions, ApiKeyFilter apiKeyFilter) {
        this.sseAuthService = sseAuthService;
        this.uiSessions = uiSessions;
        this.apiKeyFilter = apiKeyFilter;
    }

    public record AuthStatus(boolean required, boolean authenticated) {}

    @GetMapping("/status")
    @Operation(summary = "Indique si une clé API est exigée et si le navigateur a une session valide (public)")
    public AuthStatus status(@CookieValue(name = UiSessionService.COOKIE_NAME, required = false) String session) {
        boolean required = apiKeyFilter.isKeyRequired();
        return new AuthStatus(required, !required || uiSessions.isValid(session));
    }

    @PostMapping("/session")
    @Operation(summary = "Ouvre une session de l'interface web (en-tête X-API-Key exigé)")
    public ResponseEntity<Map<String, Object>> openSession(HttpServletRequest request) {
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, uiCookie(request, uiSessions.open(), uiSessions.ttlSeconds()))
                .body(Map.of("expiresInSeconds", uiSessions.ttlSeconds()));
    }

    @DeleteMapping("/session")
    @Operation(summary = "Ferme la session de l'interface web")
    public ResponseEntity<Void> closeSession(
            @CookieValue(name = UiSessionService.COOKIE_NAME, required = false) String session,
            HttpServletRequest request) {
        uiSessions.close(session);
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, uiCookie(request, "", 0))
                .build();
    }

    private static boolean isHttps(HttpServletRequest request) {
        // TLS terminé par un proxy : la requête arrive en HTTP, seul cet en-tête dit ce que voit le navigateur.
        return request.isSecure() || "https".equalsIgnoreCase(request.getHeader("X-Forwarded-Proto"));
    }

    private static String uiCookie(HttpServletRequest request, String value, long maxAgeSeconds) {
        return ResponseCookie.from(UiSessionService.COOKIE_NAME, value)
                .httpOnly(true)
                .secure(isHttps(request))
                .sameSite("Strict")
                .path("/api")
                .maxAge(maxAgeSeconds)
                .build()
                .toString();
    }

    @PostMapping("/sse-session")
    @Operation(summary = "Crée un cookie HttpOnly SPECTRA_SSE_SESSION et un jeton court pour EventSource")
    public ResponseEntity<Map<String, Object>> createSseSession(HttpServletRequest request) {
        SseAuthService.IssuedToken session = sseAuthService.issueSessionCookie();
        SseAuthService.IssuedToken shortToken = sseAuthService.issueShortToken();

        ResponseCookie cookie = ResponseCookie.from(SseAuthService.SESSION_COOKIE_NAME, session.token())
                .httpOnly(true)
                .secure(isHttps(request))
                .sameSite("Lax")
                .path("/api")
                .maxAge(session.expiresInSeconds())
                .build();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", shortToken.token());
        body.put("expiresInSeconds", shortToken.expiresInSeconds());
        body.put("sessionTtlSeconds", session.expiresInSeconds());
        body.put("cookieSet", true);

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(body);
    }

    @DeleteMapping("/sse-session")
    @Operation(summary = "Révoque la session SSE et efface le cookie HttpOnly")
    public ResponseEntity<Map<String, Object>> clearSseSession(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (SseAuthService.SESSION_COOKIE_NAME.equals(c.getName())) {
                    sseAuthService.revokeSession(c.getValue());
                }
            }
        }
        ResponseCookie expired = ResponseCookie.from(SseAuthService.SESSION_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(isHttps(request))
                .sameSite("Lax")
                .path("/api")
                .maxAge(0)
                .build();

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expired.toString())
                .body(Map.of("cleared", true));
    }
}
