package com.rahulreigns.surgeshield.benchmark;

import java.util.List;
import java.util.Map;

/**
 * Immutable benchmark result records for trial-level measurements, aggregated statistics,
 * and environment metadata.
 */
public final class BenchmarkModels {

    private BenchmarkModels() {
    }

    public record EnvironmentMetadata(
            String timestampUtc,
            String osName,
            String osArch,
            int availableProcessors,
            String javaVersion,
            String jvmName,
            long maxHeapBytes,
            String loadModelNotes
    ) {
    }

    public record TenantBreakdown(
            String tenantId,
            long totalRequests,
            long successfulResponses,
            long rateLimitedRequests,
            long concurrencyRejections,
            long failedResponses,
            double attemptedThroughputOpsPerSec,
            double successfulThroughputOpsPerSec,
            double meanLatencyMs,
            double p50LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs,
            double maxLatencyMs
    ) {
    }

    public record TrialMeasurement(
            int trialIndex,
            long totalRequests,
            long successfulResponses,
            long staleResponses,
            long failedResponses,
            long rateLimitedRequests,
            long concurrencyRejections,
            long originFetchAttempts,
            long simulatedOriginRequests,
            long coalescedRequests,
            int peakOriginConcurrency,
            double hitRate,
            double availabilityRate,
            double errorRate,
            double rejectionRate,
            double wallDurationMs,
            double attemptedThroughputOpsPerSec,
            double successfulThroughputOpsPerSec,
            double meanLatencyMs,
            double p50LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs,
            double maxLatencyMs,
            double successP99LatencyMs,
            double rejectionP99LatencyMs,
            Map<String, TenantBreakdown> perTenant
    ) {
    }

    public record ScenarioSummary(
            String scenarioId,
            String scenarioName,
            BenchmarkConfigurationMode mode,
            String workloadDetails,
            int clientConcurrency,
            int payloadBytes,
            long originLatencyMs,
            int measuredTrials,
            double meanOriginFetchAttempts,
            double stddevOriginFetchAttempts,
            Double backendRequestReductionPct,
            double meanCoalescedRequests,
            double meanPeakOriginConcurrency,
            double meanAttemptedThroughputOpsPerSec,
            double meanSuccessfulThroughputOpsPerSec,
            double stddevSuccessfulThroughputOpsPerSec,
            double meanAvailabilityRate,
            double meanErrorRate,
            double meanRejectionRate,
            double meanStaleResponses,
            double meanFailedResponses,
            double meanRateLimitedRequests,
            double meanConcurrencyRejections,
            double meanLatencyMs,
            double meanP50LatencyMs,
            double meanP95LatencyMs,
            double meanP99LatencyMs,
            double minP99LatencyMs,
            double maxP99LatencyMs,
            double stddevP99LatencyMs,
            double meanMaxLatencyMs,
            double meanSuccessP99LatencyMs,
            double meanRejectionP99LatencyMs,
            Map<String, TenantBreakdown> representativePerTenant,
            List<TrialMeasurement> trials
    ) {
    }

    public record BenchmarkReport(
            EnvironmentMetadata environment,
            List<ScenarioSummary> summaries
    ) {
    }
}
