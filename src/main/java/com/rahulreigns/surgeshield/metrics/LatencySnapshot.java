package com.rahulreigns.surgeshield.metrics;

/**
 * Immutable summary of recorded request latency percentiles in nanoseconds.
 */
public record LatencySnapshot(
        long count,
        double meanNanos,
        long p50Nanos,
        long p95Nanos,
        long p99Nanos,
        long maxNanos
) {

    public double meanMillis() {
        return meanNanos / 1_000_000.0;
    }

    public double p50Millis() {
        return p50Nanos / 1_000_000.0;
    }

    public double p95Millis() {
        return p95Nanos / 1_000_000.0;
    }

    public double p99Millis() {
        return p99Nanos / 1_000_000.0;
    }

    public double maxMillis() {
        return maxNanos / 1_000_000.0;
    }
}
