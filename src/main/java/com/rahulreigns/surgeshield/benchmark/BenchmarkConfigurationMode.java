package com.rahulreigns.surgeshield.benchmark;

/**
 * Cache resilience configurations evaluated in benchmark comparisons.
 */
public enum BenchmarkConfigurationMode {
    CONVENTIONAL_LRU("Conventional LRU"),
    LRU_WITH_SINGLEFLIGHT("LRU + Singleflight"),
    SINGLEFLIGHT_BOUNDED_CONCURRENCY("Singleflight + Bounded Concurrency"),
    FULL_SURGESHIELD("Full SurgeShield");

    private final String displayName;

    BenchmarkConfigurationMode(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }
}
