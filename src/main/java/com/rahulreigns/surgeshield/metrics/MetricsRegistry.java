package com.rahulreigns.surgeshield.metrics;

import com.rahulreigns.surgeshield.coordination.GetOutcome;
import com.rahulreigns.surgeshield.origin.OriginStatus;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.ToIntFunction;

/**
 * Thread-safe operational metrics collector tracking global and per-tenant counters,
 * active/peak concurrency gauges, cache lifecycle events, and bounded latency histograms.
 *
 * <p>Request outcome counters ({@code freshHits}, {@code staleResponses}, {@code cacheMisses},
 * {@code rateLimitedRequests}, {@code unknownTenantRequests}, {@code invalidRequests}) form a
 * mutually exclusive terminal classification so a request that misses, joins singleflight, and
 * falls back to stale data is never double-counted as both a miss and a stale response.
 */
public final class MetricsRegistry {

    private final CounterSet global = new CounterSet();
    private final ConcurrentHashMap<String, CounterSet> perTenant = new ConcurrentHashMap<>();
    private final LongAdder unknownTenantRequests = new LongAdder();
    private final LongAdder invalidRequests = new LongAdder();
    private final LongAdder upstreamFailures = new LongAdder();
    private final LongAdder internalErrors = new LongAdder();
    private final AtomicInteger activeOriginOperations = new AtomicInteger();
    private final AtomicInteger peakOriginConcurrency = new AtomicInteger();

    public void recordRequestOutcome(String tenantId, GetOutcome outcome, long durationNanos) {
        global.totalIncomingRequests.increment();
        global.latency.record(durationNanos);

        if (outcome.status() == GetOutcome.Status.INVALID_REQUEST) {
            invalidRequests.increment();
            return;
        }
        if (outcome.status() == GetOutcome.Status.UNKNOWN_TENANT) {
            unknownTenantRequests.increment();
            return;
        }

        CounterSet tenant = perTenant.computeIfAbsent(tenantId, ignored -> new CounterSet());
        tenant.totalIncomingRequests.increment();
        tenant.latency.record(durationNanos);

        switch (outcome.status()) {
            case HIT -> {
                global.freshHits.increment();
                tenant.freshHits.increment();
                global.successLatency.record(durationNanos);
                tenant.successLatency.record(durationNanos);
            }
            case STALE_HIT -> {
                global.staleResponses.increment();
                tenant.staleResponses.increment();
                global.successLatency.record(durationNanos);
                tenant.successLatency.record(durationNanos);
            }
            case MISS_LOADED -> {
                global.cacheMisses.increment();
                tenant.cacheMisses.increment();
                global.successLatency.record(durationNanos);
                tenant.successLatency.record(durationNanos);
            }
            case NOT_FOUND -> {
                global.cacheMisses.increment();
                tenant.cacheMisses.increment();
                global.successLatency.record(durationNanos);
                tenant.successLatency.record(durationNanos);
            }
            case RATE_LIMITED -> {
                global.rateLimitedRequests.increment();
                tenant.rateLimitedRequests.increment();
                global.rejectionLatency.record(durationNanos);
                tenant.rejectionLatency.record(durationNanos);
            }
            case OVERLOADED -> {
                global.cacheMisses.increment();
                tenant.cacheMisses.increment();
                global.concurrencyLimitRejections.increment();
                tenant.concurrencyLimitRejections.increment();
                global.rejectionLatency.record(durationNanos);
                tenant.rejectionLatency.record(durationNanos);
            }
            case UPSTREAM_FAILURE -> {
                global.cacheMisses.increment();
                tenant.cacheMisses.increment();
                upstreamFailures.increment();
            }
            case INTERNAL_ERROR -> {
                internalErrors.increment();
            }
            case INVALID_REQUEST, UNKNOWN_TENANT -> {
                // Already handled above.
            }
        }
    }

    public void recordSingleflightLeader(String tenantId) {
        global.singleflightLeaders.increment();
        tenantSet(tenantId).singleflightLeaders.increment();
    }

    public void recordSingleflightFollower(String tenantId) {
        global.singleflightFollowers.increment();
        tenantSet(tenantId).singleflightFollowers.increment();
    }

    public void recordCoalescedRequest(String tenantId) {
        global.coalescedRequests.increment();
        tenantSet(tenantId).coalescedRequests.increment();
    }

    public void recordOriginStart(String tenantId) {
        global.originFetchAttempts.increment();
        tenantSet(tenantId).originFetchAttempts.increment();
        int active = activeOriginOperations.incrementAndGet();
        peakOriginConcurrency.accumulateAndGet(active, Math::max);
    }

    public void recordOriginComplete(String tenantId, OriginStatus status) {
        activeOriginOperations.decrementAndGet();
        CounterSet tenant = tenantSet(tenantId);
        if (status == OriginStatus.SUCCESS) {
            global.successfulOriginFetches.increment();
            tenant.successfulOriginFetches.increment();
        } else if (status == OriginStatus.NOT_FOUND) {
            global.originNotFoundResponses.increment();
            tenant.originNotFoundResponses.increment();
        } else {
            global.failedOriginFetches.increment();
            tenant.failedOriginFetches.increment();
        }
    }

    public void recordOriginException(String tenantId) {
        activeOriginOperations.decrementAndGet();
        global.failedOriginFetches.increment();
        tenantSet(tenantId).failedOriginFetches.increment();
    }

    public void recordLruEviction(String tenantId, long count) {
        if (count <= 0) return;
        global.lruEvictions.add(count);
        if (tenantId != null) {
            tenantSet(tenantId).lruEvictions.add(count);
        }
    }

    public void recordLazyExpiration(String tenantId, long count) {
        if (count <= 0) return;
        global.lazyExpirations.add(count);
        if (tenantId != null) {
            tenantSet(tenantId).lazyExpirations.add(count);
        }
    }

    public void recordActiveExpiration(String tenantId, long count) {
        if (count <= 0) return;
        global.activeExpirations.add(count);
        if (tenantId != null) {
            tenantSet(tenantId).activeExpirations.add(count);
        }
    }

    public int activeOriginOperations() {
        return activeOriginOperations.get();
    }

    public int peakOriginConcurrency() {
        return peakOriginConcurrency.get();
    }

    public MetricsSnapshot snapshot(ToIntFunction<String> tenantCacheSizeLookup, long totalCacheSize) {
        Map<String, TenantMetricsSnapshot> tenantSnapshots = new HashMap<>(perTenant.size());
        for (Map.Entry<String, CounterSet> entry : perTenant.entrySet()) {
            String tenantId = entry.getKey();
            CounterSet cs = entry.getValue();
            int size = tenantCacheSizeLookup.applyAsInt(tenantId);
            tenantSnapshots.put(tenantId, new TenantMetricsSnapshot(
                    tenantId,
                    cs.totalIncomingRequests.sum(),
                    cs.freshHits.sum(),
                    cs.cacheMisses.sum(),
                    cs.staleResponses.sum(),
                    cs.lruEvictions.sum(),
                    cs.activeExpirations.sum(),
                    cs.lazyExpirations.sum(),
                    cs.originFetchAttempts.sum(),
                    cs.successfulOriginFetches.sum(),
                    cs.failedOriginFetches.sum(),
                    cs.originNotFoundResponses.sum(),
                    cs.singleflightLeaders.sum(),
                    cs.singleflightFollowers.sum(),
                    cs.coalescedRequests.sum(),
                    cs.rateLimitedRequests.sum(),
                    cs.concurrencyLimitRejections.sum(),
                    size,
                    cs.latency.snapshot(),
                    cs.successLatency.snapshot(),
                    cs.rejectionLatency.snapshot()));
        }
        return new MetricsSnapshot(
                global.totalIncomingRequests.sum(),
                global.freshHits.sum(),
                global.cacheMisses.sum(),
                global.staleResponses.sum(),
                global.lruEvictions.sum(),
                global.activeExpirations.sum(),
                global.lazyExpirations.sum(),
                global.originFetchAttempts.sum(),
                global.successfulOriginFetches.sum(),
                global.failedOriginFetches.sum(),
                global.originNotFoundResponses.sum(),
                global.singleflightLeaders.sum(),
                global.singleflightFollowers.sum(),
                global.coalescedRequests.sum(),
                global.rateLimitedRequests.sum(),
                global.concurrencyLimitRejections.sum(),
                unknownTenantRequests.sum(),
                invalidRequests.sum(),
                upstreamFailures.sum(),
                internalErrors.sum(),
                activeOriginOperations.get(),
                peakOriginConcurrency.get(),
                totalCacheSize,
                global.latency.snapshot(),
                global.successLatency.snapshot(),
                global.rejectionLatency.snapshot(),
                Map.copyOf(tenantSnapshots));
    }

    private CounterSet tenantSet(String tenantId) {
        return perTenant.computeIfAbsent(tenantId, ignored -> new CounterSet());
    }

    private static final class CounterSet {
        final LongAdder totalIncomingRequests = new LongAdder();
        final LongAdder freshHits = new LongAdder();
        final LongAdder cacheMisses = new LongAdder();
        final LongAdder staleResponses = new LongAdder();
        final LongAdder lruEvictions = new LongAdder();
        final LongAdder activeExpirations = new LongAdder();
        final LongAdder lazyExpirations = new LongAdder();
        final LongAdder originFetchAttempts = new LongAdder();
        final LongAdder successfulOriginFetches = new LongAdder();
        final LongAdder failedOriginFetches = new LongAdder();
        final LongAdder originNotFoundResponses = new LongAdder();
        final LongAdder singleflightLeaders = new LongAdder();
        final LongAdder singleflightFollowers = new LongAdder();
        final LongAdder coalescedRequests = new LongAdder();
        final LongAdder rateLimitedRequests = new LongAdder();
        final LongAdder concurrencyLimitRejections = new LongAdder();
        final BoundedLatencyHistogram latency = new BoundedLatencyHistogram();
        final BoundedLatencyHistogram successLatency = new BoundedLatencyHistogram();
        final BoundedLatencyHistogram rejectionLatency = new BoundedLatencyHistogram();
    }
}
