package com.rahulreigns.surgeshield.demo;

import java.util.Objects;

/**
 * Validated, tightly bounded simulation parameters accepted by the Demo API.
 *
 * <p>All bounds prevent public callers from triggering unbounded workloads, memory pressure,
 * or slow blocking runs; custom upstream origin URLs are intentionally unsupported.
 */
public record SimulationRequest(
        SimulationScenario scenario,
        int concurrentClients,
        int requestVolume,
        int originLatencyMs,
        int cacheTtlMs,
        int failureDurationMs,
        int failureProbabilityPct
) {
    public static final int MIN_CONCURRENT_CLIENTS = 1;
    public static final int MAX_CONCURRENT_CLIENTS = 64;

    public static final int MIN_REQUEST_VOLUME = 10;
    public static final int MAX_REQUEST_VOLUME = 2_000;

    public static final int MIN_ORIGIN_LATENCY_MS = 1;
    public static final int MAX_ORIGIN_LATENCY_MS = 250;

    public static final int MIN_CACHE_TTL_MS = 50;
    public static final int MAX_CACHE_TTL_MS = 10_000;

    public static final int MIN_FAILURE_DURATION_MS = 0;
    public static final int MAX_FAILURE_DURATION_MS = 1_500;

    public static final int MIN_FAILURE_PROBABILITY_PCT = 0;
    public static final int MAX_FAILURE_PROBABILITY_PCT = 100;

    public SimulationRequest {
        Objects.requireNonNull(scenario, "scenario can't be null");
        validateRange("concurrentClients", concurrentClients, MIN_CONCURRENT_CLIENTS, MAX_CONCURRENT_CLIENTS);
        validateRange("requestVolume", requestVolume, MIN_REQUEST_VOLUME, MAX_REQUEST_VOLUME);
        validateRange("originLatencyMs", originLatencyMs, MIN_ORIGIN_LATENCY_MS, MAX_ORIGIN_LATENCY_MS);
        validateRange("cacheTtlMs", cacheTtlMs, MIN_CACHE_TTL_MS, MAX_CACHE_TTL_MS);
        validateRange("failureDurationMs", failureDurationMs, MIN_FAILURE_DURATION_MS, MAX_FAILURE_DURATION_MS);
        validateRange("failureProbabilityPct", failureProbabilityPct,
                MIN_FAILURE_PROBABILITY_PCT, MAX_FAILURE_PROBABILITY_PCT);
    }

    private static void validateRange(String field, int value, int min, int max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(
                    field + " must be between " + min + " and " + max + " (got " + value + ")");
        }
    }
}
