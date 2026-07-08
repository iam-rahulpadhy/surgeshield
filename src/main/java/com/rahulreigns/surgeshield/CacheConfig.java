package com.rahulreigns.surgeshield;

import java.time.Duration;

/**
 * Immutable configuration defining expiration defaults, TTL bounds, sweeper cadence,
 * and resource limits for {@link CacheEngine} and {@link TenantCache}.
 */
public final class CacheConfig {
    private static final CacheConfig DEFAULTS = builder().build();

    private final int maxTenants;
    private final int maxEntriesPerTenant;
    private final long maxTotalEntries;
    private final long maxKeyBytes;
    private final long maxValueBytes;
    private final Duration minFreshTtl;
    private final Duration maxFreshTtl;
    private final Duration maxStaleRetention;
    private final Duration defaultFreshTtl;
    private final Duration defaultStaleRetention;
    private final Duration sweepInterval;
    private final int sweepBatchSize;

    private final long minFreshTtlNanos;
    private final long maxFreshTtlNanos;
    private final long maxStaleRetentionNanos;
    private final long sweepIntervalNanos;

    private CacheConfig(Builder builder) {
        if (builder.maxTenants <= 0) {
            throw new IllegalArgumentException("maxTenants must be positive");
        }
        if (builder.maxEntriesPerTenant <= 0) {
            throw new IllegalArgumentException("maxEntriesPerTenant must be positive");
        }
        if (builder.maxTotalEntries <= 0) {
            throw new IllegalArgumentException("maxTotalEntries must be positive");
        }
        if (builder.maxKeyBytes <= 0) {
            throw new IllegalArgumentException("maxKeyBytes must be positive");
        }
        if (builder.maxValueBytes <= 0) {
            throw new IllegalArgumentException("maxValueBytes must be positive");
        }
        if (builder.sweepBatchSize <= 0) {
            throw new IllegalArgumentException("sweepBatchSize must be positive");
        }
        if (builder.minFreshTtl == null || !builder.minFreshTtl.isPositive()) {
            throw new IllegalArgumentException("minFreshTtl must be positive");
        }
        if (builder.maxFreshTtl == null || !builder.maxFreshTtl.isPositive()) {
            throw new IllegalArgumentException("maxFreshTtl must be positive");
        }
        if (builder.maxStaleRetention == null || builder.maxStaleRetention.isNegative()) {
            throw new IllegalArgumentException("maxStaleRetention must be non-negative");
        }
        if (builder.defaultFreshTtl == null || !builder.defaultFreshTtl.isPositive()) {
            throw new IllegalArgumentException("defaultFreshTtl must be positive");
        }
        if (builder.defaultStaleRetention == null || builder.defaultStaleRetention.isNegative()) {
            throw new IllegalArgumentException("defaultStaleRetention must be non-negative");
        }
        if (builder.sweepInterval == null || builder.sweepInterval.isNegative()) {
            throw new IllegalArgumentException("sweepInterval must be non-negative");
        }

        this.minFreshTtlNanos = toNanosChecked(builder.minFreshTtl, "minFreshTtl");
        this.maxFreshTtlNanos = toNanosChecked(builder.maxFreshTtl, "maxFreshTtl");
        this.maxStaleRetentionNanos = toNanosChecked(builder.maxStaleRetention, "maxStaleRetention");
        this.sweepIntervalNanos = toNanosChecked(builder.sweepInterval, "sweepInterval");

        if (minFreshTtlNanos > maxFreshTtlNanos) {
            throw new IllegalArgumentException("minFreshTtl cannot exceed maxFreshTtl");
        }
        try {
            Math.addExact(maxFreshTtlNanos, maxStaleRetentionNanos);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                    "Combined maxFreshTtl and maxStaleRetention exceed nanosecond range", e);
        }

        long defaultFreshNanos = toNanosChecked(builder.defaultFreshTtl, "defaultFreshTtl");
        if (defaultFreshNanos < minFreshTtlNanos || defaultFreshNanos > maxFreshTtlNanos) {
            throw new IllegalArgumentException("defaultFreshTtl must be within [minFreshTtl, maxFreshTtl]");
        }
        long defaultStaleNanos = toNanosChecked(builder.defaultStaleRetention, "defaultStaleRetention");
        if (defaultStaleNanos > maxStaleRetentionNanos) {
            throw new IllegalArgumentException("defaultStaleRetention cannot exceed maxStaleRetention");
        }

        this.maxTenants = builder.maxTenants;
        this.maxEntriesPerTenant = builder.maxEntriesPerTenant;
        this.maxTotalEntries = builder.maxTotalEntries;
        this.maxKeyBytes = builder.maxKeyBytes;
        this.maxValueBytes = builder.maxValueBytes;
        this.minFreshTtl = builder.minFreshTtl;
        this.maxFreshTtl = builder.maxFreshTtl;
        this.maxStaleRetention = builder.maxStaleRetention;
        this.defaultFreshTtl = builder.defaultFreshTtl;
        this.defaultStaleRetention = builder.defaultStaleRetention;
        this.sweepInterval = builder.sweepInterval;
        this.sweepBatchSize = builder.sweepBatchSize;
    }

    public static CacheConfig defaults() {
        return DEFAULTS;
    }

    public static Builder builder() {
        return new Builder();
    }

    public int maxTenants() {
        return maxTenants;
    }

    public int maxEntriesPerTenant() {
        return maxEntriesPerTenant;
    }

    public long maxTotalEntries() {
        return maxTotalEntries;
    }

    public long maxKeyBytes() {
        return maxKeyBytes;
    }

    public long maxValueBytes() {
        return maxValueBytes;
    }

    public Duration minFreshTtl() {
        return minFreshTtl;
    }

    public Duration maxFreshTtl() {
        return maxFreshTtl;
    }

    public Duration maxStaleRetention() {
        return maxStaleRetention;
    }

    public Duration defaultFreshTtl() {
        return defaultFreshTtl;
    }

    public Duration defaultStaleRetention() {
        return defaultStaleRetention;
    }

    public Duration sweepInterval() {
        return sweepInterval;
    }

    public int sweepBatchSize() {
        return sweepBatchSize;
    }

    long sweepIntervalNanos() {
        return sweepIntervalNanos;
    }

    long validateFreshTtlNanos(Duration freshTtl) {
        if (freshTtl == null || !freshTtl.isPositive()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
        long nanos = toNanosChecked(freshTtl, "freshTtl");
        if (nanos < minFreshTtlNanos || nanos > maxFreshTtlNanos) {
            throw new IllegalArgumentException(
                    "freshTtl must be within [" + minFreshTtl + ", " + maxFreshTtl + "]");
        }
        return nanos;
    }

    long validateStaleRetentionNanos(Duration staleRetention) {
        if (staleRetention == null || staleRetention.isNegative()) {
            throw new IllegalArgumentException("staleRetention must be non-negative");
        }
        long nanos = toNanosChecked(staleRetention, "staleRetention");
        if (nanos > maxStaleRetentionNanos) {
            throw new IllegalArgumentException(
                    "staleRetention cannot exceed maxStaleRetention (" + maxStaleRetention + ")");
        }
        return nanos;
    }

    private static long toNanosChecked(Duration duration, String fieldName) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(fieldName + " exceeds nanosecond bounds", e);
        }
    }

    public static final class Builder {
        private int maxTenants = 1_024;
        private int maxEntriesPerTenant = 100_000;
        private long maxTotalEntries = 1_000_000L;
        private long maxKeyBytes = 4_096L;
        private long maxValueBytes = 1_048_576L;
        private Duration minFreshTtl = Duration.ofNanos(1);
        private Duration maxFreshTtl = Duration.ofDays(365);
        private Duration maxStaleRetention = Duration.ofDays(365);
        private Duration defaultFreshTtl = Duration.ofSeconds(10);
        private Duration defaultStaleRetention = Duration.ZERO;
        private Duration sweepInterval = Duration.ofSeconds(1);
        private int sweepBatchSize = 32;

        private Builder() {
        }

        public Builder maxTenants(int maxTenants) {
            this.maxTenants = maxTenants;
            return this;
        }

        public Builder maxEntriesPerTenant(int maxEntriesPerTenant) {
            this.maxEntriesPerTenant = maxEntriesPerTenant;
            return this;
        }

        public Builder maxTotalEntries(long maxTotalEntries) {
            this.maxTotalEntries = maxTotalEntries;
            return this;
        }

        public Builder maxKeyBytes(long maxKeyBytes) {
            this.maxKeyBytes = maxKeyBytes;
            return this;
        }

        public Builder maxValueBytes(long maxValueBytes) {
            this.maxValueBytes = maxValueBytes;
            return this;
        }

        public Builder minFreshTtl(Duration minFreshTtl) {
            this.minFreshTtl = minFreshTtl;
            return this;
        }

        public Builder maxFreshTtl(Duration maxFreshTtl) {
            this.maxFreshTtl = maxFreshTtl;
            return this;
        }

        public Builder maxStaleRetention(Duration maxStaleRetention) {
            this.maxStaleRetention = maxStaleRetention;
            return this;
        }

        public Builder defaultFreshTtl(Duration defaultFreshTtl) {
            this.defaultFreshTtl = defaultFreshTtl;
            return this;
        }

        public Builder defaultStaleRetention(Duration defaultStaleRetention) {
            this.defaultStaleRetention = defaultStaleRetention;
            return this;
        }

        public Builder sweepInterval(Duration sweepInterval) {
            this.sweepInterval = sweepInterval;
            return this;
        }

        public Builder sweepBatchSize(int sweepBatchSize) {
            this.sweepBatchSize = sweepBatchSize;
            return this;
        }

        public CacheConfig build() {
            return new CacheConfig(this);
        }
    }
}
