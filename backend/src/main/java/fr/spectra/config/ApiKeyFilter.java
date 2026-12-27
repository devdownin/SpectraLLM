package fr.spectra.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Set;

/**
 * Filtre d'authentification par clé API (header {@code X-API-Key}).
 *
 * <p>Activé uniquement si la variable d'environnement {@code SPECTRA_API_KEY}
 * (ou la propriété Spring du même nom) est non vide. Si elle est absente ou
 * vide, toutes les requêtes sont acceptées (mode développement).</p>
 *
 * <p>Chemins exemptés (même si la clé est configurée) :</p>
 * <ul>
 *   <li>{@code /actuator/**} — healthchecks Docker et sondes d'orchestrateur</li>
 *   <li>{@code /swagger-ui/**} et {@code /api-docs/**} — documentation OpenAPI</li>
 *   <li>{@code GET /api/auth/status} — dit à l'interface s'il faut demander la clé</li>
 * </ul>
 *
 * <p>L'interface web échange la clé contre une session ({@link UiSessionService}) : son cookie ouvre
 * {@code /api/**}, sauf l'ouverture de session elle-même, qui exige toujours la clé.</p>
 *
 * <p><b>Sources de la clé.</b> La clé est lue, dans l'ordre, depuis le header {@code X-API-Key},
 * puis le paramètre de requête {@code apiKey}, puis le cookie {@code X-API-Key}. Le header reste
 * le canal privilégié ; le paramètre et le cookie existent parce que l'API navigateur
 * {@code EventSource} (SSE) <b>ne peut pas envoyer d'en-tête personnalisé</b> — sans eux, activer
 * {@code SPECTRA_API_KEY} coupait tous les flux SSE ouverts via {@code EventSource} (ex. la
 * progression d'installation de modèle). ⚠️ Un paramètre de requête peut apparaître dans les
 * journaux d'accès et l'en-tête {@code Referer} : préférez le header (ou le cookie) hors SSE.</p>
 */
@Component
@Order(10)
public class ApiKeyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyFilter.class);
    private static final String HEADER = "X-API-Key";
    /** Paramètre de requête de repli — pour EventSource, qui ne peut pas poser d'en-tête. */
    private static final String QUERY_PARAM = "apiKey";
    /** Cookie de repli — même raison, sans exposer la clé dans l'URL. */
    private static final String COOKIE = "X-API-Key";

    private final String expectedKey;
    private final SseAuthService sseAuthService;
    private UiSessionService uiSessions;

    /** En-tête exigé des écritures authentifiées par cookie : un autre site ne peut pas le poser. */
    private static final String UI_HEADER = "X-Requested-With";
    private static final String UI_HEADER_VALUE = "SpectraUI";
    private static final String UI_LOGIN_PATH = "/api/auth/session";
    private static final String AUTH_STATUS_PATH = "/api/auth/status";

    @Autowired(required = false)
    void setUiSessionService(UiSessionService uiSessions) {
        this.uiSessions = uiSessions;
    }

    /** Une clé est configurée : l'API n'est pas ouverte. */
    public boolean isKeyRequired() {
        return expectedKey != null;
    }

    /** Constructeur de commodité (tests unitaires sans Environment ni SseAuthService). */
    public ApiKeyFilter(String apiKey) {
        this(apiKey, null, null);
    }

    @Autowired
    public ApiKeyFilter(@Value("${SPECTRA_API_KEY:}") String apiKey,
                        @Autowired(required = false) Environment environment,
                        @Autowired(required = false) SseAuthService sseAuthService) {
        this.expectedKey = (apiKey == null || apiKey.isBlank()) ? null : apiKey;
        this.sseAuthService = sseAuthService;
        if (this.expectedKey == null) {
            if (environment != null && environment.acceptsProfiles(Profiles.of("prod"))) {
                throw new IllegalStateException(
                        "SPECTRA_API_KEY est obligatoire lorsque le profil Spring 'prod' est actif. "
                                + "Définissez SPECTRA_API_KEY avant de démarrer en production.");
            }
            log.warn("========================================================================");
            log.warn("ATTENTION SÉCURITÉ : SPECTRA_API_KEY non configurée — API ouverte sans authentification (mode développement uniquement).");
            log.warn("Définissez SPECTRA_API_KEY avant toute exposition réseau (obligatoire en profil 'prod').");
            log.warn("========================================================================");
        } else {
            log.info("Authentification API activée (X-API-Key, cookie HttpOnly SSE, jeton court SSE)");
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Exempter les préflights CORS OPTIONS
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String path = request.getRequestURI();
        return fr.spectra.mcp.McpRequiresApiKeyFilter.hasAuthenticatedScopedCaller(request)
                || isPublicActuatorHealthProbe(path)
                || path.startsWith("/swagger-ui")
                || path.startsWith("/api-docs")
                || ("GET".equalsIgnoreCase(request.getMethod()) && AUTH_STATUS_PATH.equals(path));
    }

    /** Seules les sondes de santé (/actuator/health, liveness, readiness) restent publiques. */
    private static boolean isPublicActuatorHealthProbe(String path) {
        return "/actuator/health".equals(path) || path.startsWith("/actuator/health/");
    }

    /**
     * Flux {@code EventSource} (toujours en GET) : seuls à accepter le cookie de session et le jeton
     * court. Liste exacte et non préfixe : un nouvel endpoint reste protégé par la clé par défaut.
     */
    private static final Set<String> SSE_ENDPOINTS = Set.of(
            "/api/sse/system-load",
            "/api/sse/training-logs",
            "/api/sse/tasks",
            "/api/models/hub/install/progress");

    private static boolean isSseRequest(HttpServletRequest request) {
        return "GET".equalsIgnoreCase(request.getMethod()) && SSE_ENDPOINTS.contains(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (expectedKey == null) {
            chain.doFilter(request, response);
            return;
        }
        if (isAuthenticated(request)) {
            chain.doFilter(request, response);
            return;
        }
        log.warn("Requête rejetée — clé API invalide ou absente (URI={})", request.getRequestURI());
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"Clé API invalide ou manquante — "
                + "header X-API-Key (ou session HttpOnly SPECTRA_SSE_SESSION / sseToken pour EventSource)\"}");
    }

    private boolean isAuthenticated(HttpServletRequest request) {
        // 1. Header X-API-Key (canal principal REST)
        String header = request.getHeader(HEADER);
        if (header != null && !header.isBlank() && constantTimeEquals(expectedKey, header)) {
            return true;
        }
        // 1b. Authorization: Bearer <clé> pour les clients OpenAI standard (/v1/chat/completions, /v1/models)
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String bearer = authHeader.substring(7).trim();
            if (!bearer.isEmpty() && constantTimeEquals(expectedKey, bearer)) {
                return true;
            }
        }
        if (hasUiSession(request)) {
            return true;
        }
        // Cookie de session et jeton court : flux SSE uniquement. Ils n'ouvrent ni l'API REST, ni
        // POST /api/auth/sse-session (sinon une session se renouvellerait sans jamais présenter la clé).
        if (sseAuthService != null && isSseRequest(request)) {
            // 2. Cookie HttpOnly SPECTRA_SSE_SESSION (recommandé pour EventSource)
            String sessionCookie = readCookie(request, SseAuthService.SESSION_COOKIE_NAME);
            if (sessionCookie != null && sseAuthService.isValidSession(sessionCookie)) {
                return true;
            }
            // 3. Jeton court ?sseToken=
            String shortToken = request.getParameter(SseAuthService.SHORT_TOKEN_PARAM);
            if (shortToken != null && sseAuthService.isValidShortToken(shortToken)) {
                return true;
            }
        }
        // 4. Repli hérité (?apiKey= ou cookie X-API-Key) pour rétrocompatibilité EventSource.
        // Sur les méthodes d'écriture, un cookie hérité exige l'en-tête anti-CSRF SpectraUI.
        boolean readOnly = "GET".equalsIgnoreCase(request.getMethod()) || "HEAD".equalsIgnoreCase(request.getMethod());
        if (readOnly || UI_HEADER_VALUE.equals(request.getHeader(UI_HEADER))) {
            String provided = resolveProvidedKey(request);
            return constantTimeEquals(expectedKey, provided);
        }
        return false;
    }

    private boolean hasUiSession(HttpServletRequest request) {
        if (uiSessions == null) return false;
        String path = request.getRequestURI();
        String method = request.getMethod();
        // Sans quoi une session se renouvellerait indéfiniment sans la clé.
        boolean login = "POST".equalsIgnoreCase(method) && UI_LOGIN_PATH.equals(path);
        if (!path.startsWith("/api/") || login) return false;
        boolean readOnly = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        return (readOnly || UI_HEADER_VALUE.equals(request.getHeader(UI_HEADER)))
                && uiSessions.isValid(readCookie(request, UiSessionService.COOKIE_NAME));
    }

    static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    /**
     * Résout la clé fournie : header {@code X-API-Key}, sinon paramètre {@code apiKey}, sinon
     * cookie {@code X-API-Key}. Le premier canal non vide gagne — un EventSource passe par le
     * paramètre ou le cookie faute de pouvoir poser un en-tête.
     */
    private static String resolveProvidedKey(HttpServletRequest request) {
        String header = request.getHeader(HEADER);
        if (header != null && !header.isBlank()) {
            return header;
        }
        String param = request.getParameter(QUERY_PARAM);
        if (param != null && !param.isBlank()) {
            return param;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (COOKIE.equals(cookie.getName()) && cookie.getValue() != null
                        && !cookie.getValue().isBlank()) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }

    /** Comparaison à temps constant pour éviter une fuite de la clé par canal temporel. */
    private static boolean constantTimeEquals(String expected, String provided) {
        if (provided == null) return false;
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8));
    }
}
