package com.rahulreigns.surgeshield.metrics;

import java.util.Map;

/**
 * Immutable server-wide operational metrics snapshot including per-tenant breakdowns.
 */
public record MetricsSnapshot(
        long totalIncomingRequests,
        long freshHits,
        long cacheMisses,
        long staleResponses,
        long lruEvictions,
        long activeExpirations,
        long lazyExpirations,
        long originFetchAttempts,
        long successfulOriginFetches,
        long failedOriginFetches,
        long originNotFoundResponses,
        long singleflightLeaders,
        long singleflightFollowers,
        long coalescedRequests,
        long rateLimitedRequests,
        long concurrencyLimitRejections,
        long unknownTenantRequests,
        long invalidRequests,
        long upstreamFailures,
        long internalErrors,
        int activeOriginOperations,
        int peakOriginConcurrency,
        long currentCacheSize,
        LatencySnapshot latency,
        LatencySnapshot successLatency,
        LatencySnapshot rejectionLatency,
        Map<String, TenantMetricsSnapshot> perTenant
) {

    public double hitRate() {
        long lookups = freshHits + staleResponses + cacheMisses;
        return lookups == 0L ? 0.0 : (double) freshHits / lookups;
    }

    public long successfulResponses() {
        return successLatency.count();
    }

    public long rejectedRequests() {
        return rateLimitedRequests + concurrencyLimitRejections;
    }

    public long errorResponses() {
        return upstreamFailures + internalErrors;
    }

    public double successRate() {
        return totalIncomingRequests == 0L ? 0.0 : (double) successfulResponses() / totalIncomingRequests;
    }

    public double rejectionRate() {
        return totalIncomingRequests == 0L ? 0.0 : (double) rejectedRequests() / totalIncomingRequests;
    }

    public double errorRate() {
        return totalIncomingRequests == 0L ? 0.0 : (double) errorResponses() / totalIncomingRequests;
    }
}
