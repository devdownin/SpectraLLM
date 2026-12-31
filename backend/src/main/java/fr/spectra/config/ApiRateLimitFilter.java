package fr.spectra.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Filtre HTTP de limitation de débit sur les points d'entrée REST coûteux :
 * <ul>
 *   <li>{@code POST /api/query}, {@code /api/query/stream}, {@code /api/query/retrieve} → {@code QUERY}</li>
 *   <li>{@code POST /api/dataset/generate}, {@code /api/dataset/dpo/generate} → {@code DATASET}</li>
 *   <li>{@code POST /api/ingest}, {@code /api/ingest/url} → {@code INGEST}</li>
 * </ul>
 *
 * <p>Exécuté après {@link ApiKeyFilter} ({@code @Order(20)} vs {@code @Order(10)}) afin qu'une
 * requête non authentifiée reçoive 401 sans consommer de jetons.</p>
 */
@Component
@Order(20)
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiRateLimitFilter.class);

    private static final Map<PathPattern, ApiRateLimiter.Bucket> ROUTES = Map.of(
            pattern("/api/query"), ApiRateLimiter.Bucket.QUERY,
            pattern("/api/query/stream"), ApiRateLimiter.Bucket.QUERY,
            pattern("/api/query/retrieve"), ApiRateLimiter.Bucket.QUERY,
            pattern("/v1/chat/completions"), ApiRateLimiter.Bucket.QUERY,
            pattern("/api/dataset/generate"), ApiRateLimiter.Bucket.DATASET,
            pattern("/api/dataset/dpo/generate"), ApiRateLimiter.Bucket.DATASET,
            pattern("/api/ingest"), ApiRateLimiter.Bucket.INGEST,
            pattern("/api/ingest/url"), ApiRateLimiter.Bucket.INGEST,
            pattern("/api/auth/session"), ApiRateLimiter.Bucket.AUTH_SESSION);

    private static PathPattern pattern(String path) {
        return PathPatternParser.defaultInstance.parse(path);
    }

    private final ApiRateLimiter rateLimiter;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ApiRateLimitFilter(ApiRateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!rateLimiter.isEnabled()) {
            return true;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        return resolveBucket(request.getRequestURI()) == null;
    }

    /**
     * Même règle de correspondance que Spring MVC ({@link PathPattern}) : segments décodés et
     * paramètres de matrice ignorés. Comparer l'URI brute laissait {@code /api/%71uery} atteindre le
     * contrôleur sans consommer de jeton.
     */
    static ApiRateLimiter.Bucket resolveBucket(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String normalized = uri.length() > 1 && uri.endsWith("/")
                ? uri.substring(0, uri.length() - 1)
                : uri;
        PathContainer path = PathContainer.parsePath(normalized);
        for (Map.Entry<PathPattern, ApiRateLimiter.Bucket> route : ROUTES.entrySet()) {
            if (route.getKey().matches(path)) {
                return route.getValue();
            }
        }
        return null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        ApiRateLimiter.Bucket bucket = resolveBucket(request.getRequestURI());
        if (bucket == null) {
            chain.doFilter(request, response);
            return;
        }
        try {
            rateLimiter.acquire(bucket);
        } catch (RateLimitExceededException e) {
            log.warn("Requête limitée par débit (bucket={}, URI={}, retryAfter={}s)",
                    e.bucket(), request.getRequestURI(), e.retryAfterSeconds());
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()));
            response.setContentType("application/problem+json;charset=UTF-8");
            Map<String, Object> problem = new LinkedHashMap<>();
            problem.put("type", "about:blank");
            problem.put("title", "Trop de requêtes");
            problem.put("status", HttpStatus.TOO_MANY_REQUESTS.value());
            problem.put("detail", e.getMessage());
            problem.put("bucket", e.bucket());
            problem.put("retryAfterSeconds", e.retryAfterSeconds());
            response.getWriter().write(objectMapper.writeValueAsString(problem));
            return;
        }
        chain.doFilter(request, response);
    }
}
