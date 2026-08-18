package com.rahulreigns.surgeshield.config;

import com.rahulreigns.surgeshield.ratelimit.RateLimitPolicy;
import com.rahulreigns.surgeshield.resilience.TenantResiliencePolicy;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable configuration for singleflight coordination, bounded downstream concurrency,
 * stale fallback, background refresh, and per-tenant rate limiting.
 */
public final class CoordinatorConfig {
    private static final CoordinatorConfig DEFAULTS = builder().build();

    private final int globalMaxConcurrentFetches;
    private final int defaultTenantMaxConcurrentFetches;
    private final Map<String, Integer> perTenantMaxConcurrentFetches;
    private final Duration permitAcquireTimeout;
    private final Duration followerWaitTimeout;
    private final Duration originFetchTimeout;
    private final int maxInFlightOperations;
    private final int maxConcurrentOriginWaiters;

    private final TenantResiliencePolicy defaultResiliencePolicy;
    private final Map<String, TenantResiliencePolicy> perTenantResiliencePolicies;
    private final RateLimitPolicy defaultRateLimitPolicy;
    private final Map<String, RateLimitPolicy> perTenantRateLimitPolicies;
    private final int refreshMaxConcurrency;
    private final int refreshQueueCapacity;
    private final Duration refreshFailureCooldown;
    private final Duration refreshMaxBackoff;
    private final boolean singleflightEnabled;
    private final boolean downstreamConcurrencyLimitEnabled;

    private CoordinatorConfig(Builder builder) {
        if (builder.globalMaxConcurrentFetches <= 0) {
            throw new IllegalArgumentException("globalMaxConcurrentFetches must be positive");
        }
        if (builder.defaultTenantMaxConcurrentFetches <= 0) {
            throw new IllegalArgumentException("defaultTenantMaxConcurrentFetches must be positive");
        }
        if (builder.permitAcquireTimeout == null || builder.permitAcquireTimeout.isNegative()) {
            throw new IllegalArgumentException("permitAcquireTimeout must be non-negative");
        }
        if (builder.followerWaitTimeout == null || !builder.followerWaitTimeout.isPositive()) {
            throw new IllegalArgumentException("followerWaitTimeout must be positive");
        }
        if (builder.originFetchTimeout == null || !builder.originFetchTimeout.isPositive()) {
            throw new IllegalArgumentException("originFetchTimeout must be positive");
        }
        if (builder.maxInFlightOperations <= 0) {
            throw new IllegalArgumentException("maxInFlightOperations must be positive");
        }
        if (builder.maxConcurrentOriginWaiters < 0) {
            throw new IllegalArgumentException("maxConcurrentOriginWaiters must be non-negative");
        }
        if (builder.refreshMaxConcurrency <= 0) {
            throw new IllegalArgumentException("refreshMaxConcurrency must be positive");
        }
        if (builder.refreshQueueCapacity <= 0) {
            throw new IllegalArgumentException("refreshQueueCapacity must be positive");
        }
        if (builder.refreshFailureCooldown == null || builder.refreshFailureCooldown.isNegative()) {
            throw new IllegalArgumentException("refreshFailureCooldown must be non-negative");
        }
        if (builder.refreshMaxBackoff == null || builder.refreshMaxBackoff.isNegative()) {
            throw new IllegalArgumentException("refreshMaxBackoff must be non-negative");
        }
        long cooldownNanos = toNanosChecked(builder.refreshFailureCooldown, "refreshFailureCooldown");
        long maxBackoffNanos = toNanosChecked(builder.refreshMaxBackoff, "refreshMaxBackoff");
        if (maxBackoffNanos < cooldownNanos) {
            throw new IllegalArgumentException("refreshMaxBackoff cannot be less than refreshFailureCooldown");
        }

        Objects.requireNonNull(builder.defaultResiliencePolicy, "defaultResiliencePolicy can't be null");
        Objects.requireNonNull(builder.defaultRateLimitPolicy, "defaultRateLimitPolicy can't be null");

        this.perTenantMaxConcurrentFetches = validateTenantMap(
                builder.perTenantMaxConcurrentFetches, "perTenantMaxConcurrentFetches",
                limit -> {
                    if (limit == null || limit <= 0) {
                        throw new IllegalArgumentException("Per-tenant concurrency limit must be positive");
                    }
                });
        this.perTenantResiliencePolicies = validateTenantMap(
                builder.perTenantResiliencePolicies, "perTenantResiliencePolicies",
                policy -> Objects.requireNonNull(policy, "Resilience policy can't be null"));
        this.perTenantRateLimitPolicies = validateTenantMap(
                builder.perTenantRateLimitPolicies, "perTenantRateLimitPolicies",
                policy -> Objects.requireNonNull(policy, "RateLimit policy can't be null"));

        this.globalMaxConcurrentFetches = builder.globalMaxConcurrentFetches;
        this.defaultTenantMaxConcurrentFetches = builder.defaultTenantMaxConcurrentFetches;
        this.permitAcquireTimeout = builder.permitAcquireTimeout;
        this.followerWaitTimeout = builder.followerWaitTimeout;
        this.originFetchTimeout = builder.originFetchTimeout;
        this.maxInFlightOperations = builder.maxInFlightOperations;
        this.maxConcurrentOriginWaiters = builder.maxConcurrentOriginWaiters;
        this.defaultResiliencePolicy = builder.defaultResiliencePolicy;
        this.defaultRateLimitPolicy = builder.defaultRateLimitPolicy;
        this.refreshMaxConcurrency = builder.refreshMaxConcurrency;
        this.refreshQueueCapacity = builder.refreshQueueCapacity;
        this.refreshFailureCooldown = builder.refreshFailureCooldown;
        this.refreshMaxBackoff = builder.refreshMaxBackoff;
        this.singleflightEnabled = builder.singleflightEnabled;
        this.downstreamConcurrencyLimitEnabled = builder.downstreamConcurrencyLimitEnabled;
    }

    private static <V> Map<String, V> validateTenantMap(
            Map<String, V> source,
            String fieldName,
            java.util.function.Consumer<V> valueValidator) {
        Map<String, V> validated = new HashMap<>(source.size());
        for (Map.Entry<String, V> entry : source.entrySet()) {
            String tenant = entry.getKey();
            if (tenant == null || tenant.isBlank()) {
                throw new IllegalArgumentException("Tenant ID in " + fieldName + " can't be blank");
            }
            valueValidator.accept(entry.getValue());
            validated.put(tenant, entry.getValue());
        }
        return Map.copyOf(validated);
    }

    private static long toNanosChecked(Duration duration, String field) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(field + " exceeds nanosecond bounds", e);
        }
    }

    public static CoordinatorConfig defaults() {
        return DEFAULTS;
    }

    public static Builder builder() {
        return new Builder();
    }

    public int globalMaxConcurrentFetches() {
        return globalMaxConcurrentFetches;
    }

    public int defaultTenantMaxConcurrentFetches() {
        return defaultTenantMaxConcurrentFetches;
    }

    public Map<String, Integer> perTenantMaxConcurrentFetches() {
        return perTenantMaxConcurrentFetches;
    }

    public int tenantMaxConcurrentFetches(String tenantId) {
        return perTenantMaxConcurrentFetches.getOrDefault(tenantId, defaultTenantMaxConcurrentFetches);
    }

    public Duration permitAcquireTimeout() {
        return permitAcquireTimeout;
    }

    public Duration followerWaitTimeout() {
        return followerWaitTimeout;
    }

    public Duration originFetchTimeout() {
        return originFetchTimeout;
    }

    public int maxInFlightOperations() {
        return maxInFlightOperations;
    }

    public int maxConcurrentOriginWaiters() {
        return maxConcurrentOriginWaiters;
    }

    public TenantResiliencePolicy defaultResiliencePolicy() {
        return defaultResiliencePolicy;
    }

    public Map<String, TenantResiliencePolicy> perTenantResiliencePolicies() {
        return perTenantResiliencePolicies;
    }

    public TenantResiliencePolicy tenantResiliencePolicy(String tenantId) {
        return perTenantResiliencePolicies.getOrDefault(tenantId, defaultResiliencePolicy);
    }

    public RateLimitPolicy defaultRateLimitPolicy() {
        return defaultRateLimitPolicy;
    }

    public Map<String, RateLimitPolicy> perTenantRateLimitPolicies() {
        return perTenantRateLimitPolicies;
    }

    public int refreshMaxConcurrency() {
        return refreshMaxConcurrency;
    }

    public int refreshQueueCapacity() {
        return refreshQueueCapacity;
    }

    public Duration refreshFailureCooldown() {
        return refreshFailureCooldown;
    }

    public Duration refreshMaxBackoff() {
        return refreshMaxBackoff;
    }

    public boolean singleflightEnabled() {
        return singleflightEnabled;
    }

    public boolean downstreamConcurrencyLimitEnabled() {
        return downstreamConcurrencyLimitEnabled;
    }

    public static final class Builder {
        private int globalMaxConcurrentFetches = 64;
        private int defaultTenantMaxConcurrentFetches = 16;
        private final Map<String, Integer> perTenantMaxConcurrentFetches = new HashMap<>();
        private Duration permitAcquireTimeout = Duration.ofMillis(250);
        private Duration followerWaitTimeout = Duration.ofSeconds(5);
        private Duration originFetchTimeout = Duration.ofSeconds(5);
        private int maxInFlightOperations = 4_096;
        private int maxConcurrentOriginWaiters = 1_024;
        private TenantResiliencePolicy defaultResiliencePolicy = TenantResiliencePolicy.strict();
        private final Map<String, TenantResiliencePolicy> perTenantResiliencePolicies = new HashMap<>();
        private RateLimitPolicy defaultRateLimitPolicy = RateLimitPolicy.unlimited();
        private final Map<String, RateLimitPolicy> perTenantRateLimitPolicies = new HashMap<>();
        private int refreshMaxConcurrency = 16;
        private int refreshQueueCapacity = 256;
        private Duration refreshFailureCooldown = Duration.ofSeconds(1);
        private Duration refreshMaxBackoff = Duration.ofSeconds(30);
        private boolean singleflightEnabled = true;
        private boolean downstreamConcurrencyLimitEnabled = true;

        private Builder() {
        }

        public Builder globalMaxConcurrentFetches(int globalMaxConcurrentFetches) {
            this.globalMaxConcurrentFetches = globalMaxConcurrentFetches;
            return this;
        }

        public Builder defaultTenantMaxConcurrentFetches(int defaultTenantMaxConcurrentFetches) {
            this.defaultTenantMaxConcurrentFetches = defaultTenantMaxConcurrentFetches;
            return this;
        }

        public Builder tenantMaxConcurrentFetches(String tenantId, int limit) {
            Objects.requireNonNull(tenantId, "tenantId can't be null");
            this.perTenantMaxConcurrentFetches.put(tenantId, limit);
            return this;
        }

        public Builder perTenantMaxConcurrentFetches(Map<String, Integer> limits) {
            Objects.requireNonNull(limits, "limits can't be null");
            this.perTenantMaxConcurrentFetches.clear();
            this.perTenantMaxConcurrentFetches.putAll(limits);
            return this;
        }

        public Builder permitAcquireTimeout(Duration permitAcquireTimeout) {
            this.permitAcquireTimeout = permitAcquireTimeout;
            return this;
        }

        public Builder followerWaitTimeout(Duration followerWaitTimeout) {
            this.followerWaitTimeout = followerWaitTimeout;
            return this;
        }

        public Builder originFetchTimeout(Duration originFetchTimeout) {
            this.originFetchTimeout = originFetchTimeout;
            return this;
        }

        public Builder maxInFlightOperations(int maxInFlightOperations) {
            this.maxInFlightOperations = maxInFlightOperations;
            return this;
        }

        public Builder maxConcurrentOriginWaiters(int maxConcurrentOriginWaiters) {
            this.maxConcurrentOriginWaiters = maxConcurrentOriginWaiters;
            return this;
        }

        public Builder defaultResiliencePolicy(TenantResiliencePolicy defaultResiliencePolicy) {
            this.defaultResiliencePolicy = defaultResiliencePolicy;
            return this;
        }

        public Builder tenantResiliencePolicy(String tenantId, TenantResiliencePolicy policy) {
            Objects.requireNonNull(tenantId, "tenantId can't be null");
            this.perTenantResiliencePolicies.put(tenantId, policy);
            return this;
        }

        public Builder defaultRateLimitPolicy(RateLimitPolicy defaultRateLimitPolicy) {
            this.defaultRateLimitPolicy = defaultRateLimitPolicy;
            return this;
        }

        public Builder tenantRateLimitPolicy(String tenantId, RateLimitPolicy policy) {
            Objects.requireNonNull(tenantId, "tenantId can't be null");
            this.perTenantRateLimitPolicies.put(tenantId, policy);
            return this;
        }

        public Builder refreshMaxConcurrency(int refreshMaxConcurrency) {
            this.refreshMaxConcurrency = refreshMaxConcurrency;
            return this;
        }

        public Builder refreshQueueCapacity(int refreshQueueCapacity) {
            this.refreshQueueCapacity = refreshQueueCapacity;
            return this;
        }

        public Builder refreshFailureCooldown(Duration refreshFailureCooldown) {
            this.refreshFailureCooldown = refreshFailureCooldown;
            return this;
        }

        public Builder refreshMaxBackoff(Duration refreshMaxBackoff) {
            this.refreshMaxBackoff = refreshMaxBackoff;
            return this;
        }

        public Builder singleflightEnabled(boolean singleflightEnabled) {
            this.singleflightEnabled = singleflightEnabled;
            return this;
        }

        public Builder downstreamConcurrencyLimitEnabled(boolean downstreamConcurrencyLimitEnabled) {
            this.downstreamConcurrencyLimitEnabled = downstreamConcurrencyLimitEnabled;
            return this;
        }

        public CoordinatorConfig build() {
            return new CoordinatorConfig(this);
        }
    }
}
