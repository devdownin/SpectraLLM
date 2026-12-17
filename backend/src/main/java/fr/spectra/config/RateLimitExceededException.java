package fr.spectra.config;

/**
 * Levée lorsqu'un point d'entrée coûteux dépasse sa limite de débit configurée.
 * Traduite en HTTP 429 Too Many Requests avec en-tête {@code Retry-After}.
 */
public class RateLimitExceededException extends RuntimeException {

    private final String bucket;
    private final long retryAfterMs;

    public RateLimitExceededException(String bucket, long retryAfterMs, String message) {
        super(message);
        this.bucket = bucket;
        this.retryAfterMs = Math.max(0L, retryAfterMs);
    }

    public String bucket() {
        return bucket;
    }

    public long retryAfterMs() {
        return retryAfterMs;
    }

    public long retryAfterSeconds() {
        return Math.max(1L, (long) Math.ceil(retryAfterMs / 1000.0));
    }
}
