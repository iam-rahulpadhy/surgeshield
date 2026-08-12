package com.rahulreigns.surgeshield.ratelimit;

/**
 * Token-bucket rate-limiting configuration for a tenant.
 */
public record RateLimitPolicy(
        boolean enabled,
        long bucketCapacity,
        double refillTokensPerSecond
) {
    private static final RateLimitPolicy UNLIMITED = new RateLimitPolicy(false, 1L, 1.0);

    public RateLimitPolicy {
        if (enabled) {
            if (bucketCapacity <= 0) {
                throw new IllegalArgumentException("bucketCapacity must be positive");
            }
            if (!Double.isFinite(refillTokensPerSecond) || refillTokensPerSecond <= 0.0) {
                throw new IllegalArgumentException("refillTokensPerSecond must be finite and positive");
            }
        }
    }

    public static RateLimitPolicy unlimited() {
        return UNLIMITED;
    }

    public static RateLimitPolicy of(long bucketCapacity, double refillTokensPerSecond) {
        return new RateLimitPolicy(true, bucketCapacity, refillTokensPerSecond);
    }
}
