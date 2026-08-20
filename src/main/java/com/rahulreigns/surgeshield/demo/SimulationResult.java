package com.rahulreigns.surgeshield.demo;

import java.util.Map;

/**
 * Immutable side-by-side results returned by {@link SimulationRunner} for the dashboard.
 */
public final class SimulationResult {

    public record TenantSimulationMetrics(
            String tenantId,
            long incomingRequests,
            long successfulResponses,
            long freshResponses,
            long staleResponses,
            long failedResponses,
            long rejectedResponses,
            long rateLimitedRequests,
            long concurrencyRejections,
            long downstreamFetches,
            double throughputOpsPerSec,
            double p50LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs
    ) {
    }

    public record EngineRunReport(
            String mode,
            long incomingRequests,
            long downstreamFetches,
            long successfulOriginFetches,
            long failedOriginFetches,
            double throughputOpsPerSec,
            double attemptedThroughputOpsPerSec,
            double meanLatencyMs,
            double p50LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs,
            double maxLatencyMs,
            double hitRatePct,
            double availabilityPct,
            long freshCacheHits,
            long freshResponses,
            long staleResponses,
            long failedResponses,
            long rejectedResponses,
            long rateLimitedRequests,
            long concurrencyRejections,
            long coalescedRequests,
            int peakDownstreamConcurrency,
            long cacheSizeEntries,
            long wallDurationMs,
            Map<String, TenantSimulationMetrics> perTenant
    ) {
    }

    private final String simulationId;
    private final String timestampUtc;
    private final SimulationRequest request;
    private final EngineRunReport conventional;
    private final EngineRunReport surgeShield;
    private final Double backendRequestReductionPct;
    private final long totalDurationMs;

    public SimulationResult(
            String simulationId,
            String timestampUtc,
            SimulationRequest request,
            EngineRunReport conventional,
            EngineRunReport surgeShield,
            Double backendRequestReductionPct,
            long totalDurationMs) {
        this.simulationId = simulationId;
        this.timestampUtc = timestampUtc;
        this.request = request;
        this.conventional = conventional;
        this.surgeShield = surgeShield;
        this.backendRequestReductionPct = backendRequestReductionPct;
        this.totalDurationMs = totalDurationMs;
    }

    public String simulationId() {
        return simulationId;
    }

    public String timestampUtc() {
        return timestampUtc;
    }

    public SimulationRequest request() {
        return request;
    }

    public EngineRunReport conventional() {
        return conventional;
    }

    public EngineRunReport surgeShield() {
        return surgeShield;
    }

    public Double backendRequestReductionPct() {
        return backendRequestReductionPct;
    }

    public long totalDurationMs() {
        return totalDurationMs;
    }
}
