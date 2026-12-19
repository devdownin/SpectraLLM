package fr.spectra.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Limiteur de débit par seau à jetons (token bucket) pour les points d'entrée REST coûteux
 * ({@code /api/query}, génération de dataset/DPO, ingestion, commentaires IA).
 *
 * <p>Même philosophie que {@link fr.spectra.mcp.McpRateLimiter} : un seau par famille d'opérations
 * pour protéger le serveur LLM / embedding contre les boucles ou rafales. Régler {@code callsPerMinute}
 * à {@code 0} désactive la limite d'un seau ; {@code spectra.rate-limit.enabled=false} désactive
 * globalement le filtre.</p>
 */
@Component
public class ApiRateLimiter {

    public enum Bucket {
        QUERY("query"),
        DATASET("dataset"),
        INGEST("ingest"),
        AI_COMMENTS("ai-comments"),
        AUTH_SESSION("auth-session");

        private final String label;

        Bucket(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record BucketConfig(int callsPerMinute, int burst) {}

    private static final class TokenBucket {
        private final String label;
        private final int callsPerMinute;
        private final double capacity;
        private final LongSupplier nanoClock;
        private double tokens;
        private long lastRefill;

        TokenBucket(String label, int callsPerMinute, int burst, LongSupplier nanoClock) {
            this.label = label;
            this.callsPerMinute = callsPerMinute;
            this.capacity = Math.max(1, burst);
            this.nanoClock = nanoClock;
            this.tokens = capacity;
            this.lastRefill = nanoClock.getAsLong();
        }

        long tryConsume() {
            if (callsPerMinute <= 0) {
                return 0L;
            }
            synchronized (this) {
                double perNano = callsPerMinute / 60e9;
                long now = nanoClock.getAsLong();
                long elapsed = Math.max(0L, now - lastRefill);
                tokens = Math.min(capacity, tokens + elapsed * perNano);
                lastRefill = now;
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return 0L;
                }
                return Math.max(1L, (long) Math.ceil((1.0 - tokens) / perNano / 1e6));
            }
        }
    }

    private final boolean enabled;
    private final Map<Bucket, TokenBucket> buckets = new EnumMap<>(Bucket.class);
    private final MeterRegistry meterRegistry;

    @Autowired
    public ApiRateLimiter(
            @Value("${spectra.rate-limit.enabled:true}") boolean enabled,
            @Value("${spectra.rate-limit.query.calls-per-minute:60}") int queryPerMinute,
            @Value("${spectra.rate-limit.query.burst:15}") int queryBurst,
            @Value("${spectra.rate-limit.dataset.calls-per-minute:10}") int datasetPerMinute,
            @Value("${spectra.rate-limit.dataset.burst:3}") int datasetBurst,
            @Value("${spectra.rate-limit.ingest.calls-per-minute:30}") int ingestPerMinute,
            @Value("${spectra.rate-limit.ingest.burst:10}") int ingestBurst,
            @Value("${spectra.rate-limit.ai-comments.calls-per-minute:20}") int aiCommentsPerMinute,
            @Value("${spectra.rate-limit.ai-comments.burst:5}") int aiCommentsBurst,
            @Value("${spectra.rate-limit.auth-session.calls-per-minute:10}") int authSessionPerMinute,
            @Value("${spectra.rate-limit.auth-session.burst:5}") int authSessionBurst,
            @Autowired(required = false) MeterRegistry meterRegistry) {
        this(enabled, Map.of(
                Bucket.QUERY, new BucketConfig(queryPerMinute, queryBurst),
                Bucket.DATASET, new BucketConfig(datasetPerMinute, datasetBurst),
                Bucket.INGEST, new BucketConfig(ingestPerMinute, ingestBurst),
                Bucket.AI_COMMENTS, new BucketConfig(aiCommentsPerMinute, aiCommentsBurst),
                Bucket.AUTH_SESSION, new BucketConfig(authSessionPerMinute, authSessionBurst)
        ), System::nanoTime, meterRegistry);
    }

    ApiRateLimiter(boolean enabled, Map<Bucket, BucketConfig> configs,
                   LongSupplier nanoClock, MeterRegistry meterRegistry) {
        this.enabled = enabled;
        this.meterRegistry = meterRegistry;
        for (Bucket b : Bucket.values()) {
            BucketConfig cfg = configs.getOrDefault(b, new BucketConfig(0, 1));
            this.buckets.put(b, new TokenBucket(b.label(), cfg.callsPerMinute(), cfg.burst(), nanoClock));
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Consomme un jeton dans le seau demandé, ou lève {@link RateLimitExceededException}.
     */
    public void acquire(Bucket bucket) {
        if (!enabled || bucket == null) {
            return;
        }
        TokenBucket tb = buckets.get(bucket);
        if (tb == null) {
            return;
        }
        long waitMs = tb.tryConsume();
        if (waitMs > 0L) {
            if (meterRegistry != null) {
                meterRegistry.counter("spectra.api.rate_limit.rejected", "bucket", bucket.label()).increment();
            }
            long waitSec = Math.max(1L, (long) Math.ceil(waitMs / 1000.0));
            String msg = "Limite de débit atteinte pour « %s » (%d appels/min, rafale %d). Réessayez dans %d s."
                    .formatted(tb.label, tb.callsPerMinute, (int) tb.capacity, waitSec);
            throw new RateLimitExceededException(bucket.label(), waitMs, msg);
        }
    }
}
