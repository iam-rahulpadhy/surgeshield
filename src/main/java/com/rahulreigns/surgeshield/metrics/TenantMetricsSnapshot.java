package com.rahulreigns.surgeshield.metrics;

/**
 * Immutable operational metrics snapshot for a single tenant.
 */
public record TenantMetricsSnapshot(
        String tenantId,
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
        int currentCacheSize,
        LatencySnapshot latency,
        LatencySnapshot successLatency,
        LatencySnapshot rejectionLatency
) {

    public double hitRate() {
        long lookups = freshHits + staleResponses + cacheMisses;
        return lookups == 0L ? 0.0 : (double) freshHits / lookups;
    }

    public double successRate() {
        return totalIncomingRequests == 0L ? 0.0 : (double) successfulResponses() / totalIncomingRequests;
    }

    public long successfulResponses() {
        return successLatency.count();
    }

    public double rejectionRate() {
        return totalIncomingRequests == 0L
                ? 0.0
                : (double) (rateLimitedRequests + concurrencyLimitRejections) / totalIncomingRequests;
    }
}
