package com.rahulreigns.surgeshield.ratelimit;

import com.rahulreigns.surgeshield.TimeSource;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe per-tenant token-bucket rate limiter backed by a monotonic {@link TimeSource}.
 *
 * <p>Each tenant maintains an independent token bucket supporting bursts up to
 * {@link RateLimitPolicy#bucketCapacity()} while enforcing a sustained refill rate without
 * sleeping under locks.
 */
public final class TokenBucketRateLimiter {
    private final RateLimitPolicy defaultPolicy;
    private final Map<String, RateLimitPolicy> perTenantPolicies;
    private final TimeSource timeSource;
    private final ConcurrentHashMap<String, TenantBucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(
            RateLimitPolicy defaultPolicy,
            Map<String, RateLimitPolicy> perTenantPolicies,
            TimeSource timeSource) {
        this.defaultPolicy = Objects.requireNonNull(defaultPolicy, "defaultPolicy can't be null");
        this.perTenantPolicies = Map.copyOf(
                Objects.requireNonNull(perTenantPolicies, "perTenantPolicies can't be null"));
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource can't be null");
    }

    public boolean tryAcquire(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId can't be blank");
        }
        RateLimitPolicy policy = perTenantPolicies.getOrDefault(tenantId, defaultPolicy);
        if (!policy.enabled()) {
            return true;
        }
        TenantBucket bucket = buckets.computeIfAbsent(
                tenantId, ignored -> new TenantBucket(policy, timeSource));
        return bucket.tryAcquire();
    }

    public double availableTokens(String tenantId) {
        RateLimitPolicy policy = perTenantPolicies.getOrDefault(tenantId, defaultPolicy);
        if (!policy.enabled()) {
            return Double.POSITIVE_INFINITY;
        }
        TenantBucket bucket = buckets.get(tenantId);
        return bucket == null ? policy.bucketCapacity() : bucket.availableTokens();
    }

    public void resetTenant(String tenantId) {
        if (tenantId != null) {
            buckets.remove(tenantId);
        }
    }

    private static final class TenantBucket {
        private final long capacity;
        private final double refillTokensPerSecond;
        private final TimeSource timeSource;
        private final ReentrantLock lock = new ReentrantLock();
        private double tokens;
        private long lastRefillNanos;

        private TenantBucket(RateLimitPolicy policy, TimeSource timeSource) {
            this.capacity = policy.bucketCapacity();
            this.refillTokensPerSecond = policy.refillTokensPerSecond();
            this.timeSource = timeSource;
            this.tokens = policy.bucketCapacity();
            this.lastRefillNanos = timeSource.nanoTime();
        }

        private boolean tryAcquire() {
            lock.lock();
            try {
                refillLocked();
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return true;
                }
                return false;
            } finally {
                lock.unlock();
            }
        }

        private double availableTokens() {
            lock.lock();
            try {
                refillLocked();
                return tokens;
            } finally {
                lock.unlock();
            }
        }

        private void refillLocked() {
            long now = timeSource.nanoTime();
            long elapsedNanos = now - lastRefillNanos;
            if (elapsedNanos > 0) {
                double added = (elapsedNanos / 1_000_000_000.0) * refillTokensPerSecond;
                tokens = Math.min(capacity, tokens + added);
                lastRefillNanos = now;
            }
        }
    }
}
