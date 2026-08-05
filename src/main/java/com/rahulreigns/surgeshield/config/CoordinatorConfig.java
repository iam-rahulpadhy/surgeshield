package com.rahulreigns.surgeshield.config;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable configuration for singleflight coordination and bounded downstream concurrency.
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

        Map<String, Integer> validatedOverrides = new HashMap<>(builder.perTenantMaxConcurrentFetches.size());
        for (Map.Entry<String, Integer> entry : builder.perTenantMaxConcurrentFetches.entrySet()) {
            String tenant = entry.getKey();
            Integer limit = entry.getValue();
            if (tenant == null || tenant.isBlank()) {
                throw new IllegalArgumentException("Tenant ID in perTenantMaxConcurrentFetches can't be blank");
            }
            if (limit == null || limit <= 0) {
                throw new IllegalArgumentException("Per-tenant concurrency limit must be positive for " + tenant);
            }
            validatedOverrides.put(tenant, limit);
        }

        this.globalMaxConcurrentFetches = builder.globalMaxConcurrentFetches;
        this.defaultTenantMaxConcurrentFetches = builder.defaultTenantMaxConcurrentFetches;
        this.perTenantMaxConcurrentFetches = Map.copyOf(validatedOverrides);
        this.permitAcquireTimeout = builder.permitAcquireTimeout;
        this.followerWaitTimeout = builder.followerWaitTimeout;
        this.originFetchTimeout = builder.originFetchTimeout;
        this.maxInFlightOperations = builder.maxInFlightOperations;
        this.maxConcurrentOriginWaiters = builder.maxConcurrentOriginWaiters;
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

    public static final class Builder {
        private int globalMaxConcurrentFetches = 64;
        private int defaultTenantMaxConcurrentFetches = 16;
        private final Map<String, Integer> perTenantMaxConcurrentFetches = new HashMap<>();
        private Duration permitAcquireTimeout = Duration.ofMillis(250);
        private Duration followerWaitTimeout = Duration.ofSeconds(5);
        private Duration originFetchTimeout = Duration.ofSeconds(5);
        private int maxInFlightOperations = 4_096;
        private int maxConcurrentOriginWaiters = 1_024;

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

        public CoordinatorConfig build() {
            return new CoordinatorConfig(this);
        }
    }
}
