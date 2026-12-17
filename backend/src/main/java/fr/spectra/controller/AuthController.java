package fr.spectra.controller;

import fr.spectra.config.SseAuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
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

    public AuthController(SseAuthService sseAuthService) {
        this.sseAuthService = sseAuthService;
    }

    @PostMapping("/sse-session")
    @Operation(summary = "Crée un cookie HttpOnly SPECTRA_SSE_SESSION et un jeton court pour EventSource")
    public ResponseEntity<Map<String, Object>> createSseSession(HttpServletRequest request) {
        SseAuthService.IssuedToken session = sseAuthService.issueSessionCookie();
        SseAuthService.IssuedToken shortToken = sseAuthService.issueShortToken();

        ResponseCookie cookie = ResponseCookie.from(SseAuthService.SESSION_COOKIE_NAME, session.token())
                .httpOnly(true)
                .secure(request.isSecure())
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
                .secure(request.isSecure())
                .sameSite("Lax")
                .path("/api")
                .maxAge(0)
                .build();

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expired.toString())
                .body(Map.of("cleared", true));
    }
}
