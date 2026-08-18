package com.rahulreigns.surgeshield.metrics;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.FakeTimeSource;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.coordination.CacheCoordinator;
import com.rahulreigns.surgeshield.coordination.GetOutcome;
import com.rahulreigns.surgeshield.origin.FakeOriginLoader;
import com.rahulreigns.surgeshield.origin.OriginResult;
import com.rahulreigns.surgeshield.ratelimit.RateLimitPolicy;
import com.rahulreigns.surgeshield.resilience.TenantResiliencePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsTest {

    @Test
    void boundedHistogramComputesAccurateMeanPercentilesAndMaxAcrossScales() {
        BoundedLatencyHistogram histogram = new BoundedLatencyHistogram();

        // 100 samples: 1ms .. 100ms
        for (int ms = 1; ms <= 100; ms++) {
            histogram.record(TimeUnit.MILLISECONDS.toNanos(ms));
        }

        LatencySnapshot snap = histogram.snapshot();
        assertEquals(100L, snap.count());
        assertEquals(TimeUnit.MILLISECONDS.toNanos(100), snap.maxNanos());
        assertEquals(50.5, snap.meanMillis(), 0.01);
        assertEquals(50.0, snap.p50Millis(), 2.5);
        assertEquals(95.0, snap.p95Millis(), 4.0);
        assertEquals(99.0, snap.p99Millis(), 4.0);
        assertTrue(snap.p50Nanos() <= snap.p95Nanos());
        assertTrue(snap.p95Nanos() <= snap.p99Nanos());
        assertTrue(snap.p99Nanos() <= snap.maxNanos());
    }

    @Test
    @Timeout(10)
    void metricsAvoidDoubleCountingOnStaleFallbackFollowersAndAccuratelyTrackLifecycleEvents() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(Duration.ofSeconds(10))
                .defaultStaleRetention(Duration.ofSeconds(50))
                .build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .tenantResiliencePolicy("t1", TenantResiliencePolicy.staleIfErrorOnly())
                .tenantRateLimitPolicy("t1", RateLimitPolicy.of(25, 0.001))
                .build();

        CountDownLatch originEntered = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        byte[] v1 = "v1".getBytes(StandardCharsets.UTF_8);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig, clock);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         if (clock.nanoTime() == 0L) {
                             return OriginResult.success(v1);
                         }
                         originEntered.countDown();
                         try {
                             releaseOrigin.await(5, TimeUnit.SECONDS);
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         }
                         return OriginResult.transientFailure(503, "down");
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 2);

            // 1. Seed k1 (miss -> origin), hit k1 (fresh), insert k2 & k3 to cause 1 LRU eviction
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "k1").status());
            assertEquals(GetOutcome.Status.HIT, coordinator.get("t1", "k1").status());
            cache.put("t1", "k2", v1);
            cache.put("t1", "k3", v1); // evicts k1 via LRU

            // Re-seed k1 for stale fallback test (capacity 2 -> evicts k2)
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "k1").status());

            // 2. Advance into STALE window; 10 concurrent callers miss fresh cache, coalesce (1 leader + 9 followers),
            //    origin fails transiently, and ALL 10 receive STALE_HIT via stale-if-error -> NO double counting!
            clock.advance(Duration.ofSeconds(15));
            int callers = 10;
            CyclicBarrier gate = new CyclicBarrier(callers);
            List<Future<GetOutcome>> futures = new ArrayList<>(callers);
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return coordinator.get("t1", "k1");
                }));
            }
            assertTrue(originEntered.await(3, TimeUnit.SECONDS));
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (coordinator.metricsSnapshot().singleflightFollowers() < callers - 1
                    && System.nanoTime() < waitDeadline) {
                Thread.onSpinWait();
            }
            assertEquals(callers - 1, coordinator.metricsSnapshot().singleflightFollowers());
            releaseOrigin.countDown();

            for (Future<GetOutcome> f : futures) {
                assertEquals(GetOutcome.Status.STALE_HIT, f.get(3, TimeUnit.SECONDS).status());
            }

            // 3. Advance past hard expiration -> k1 & k3 actively swept, plus test lazy expiration
            clock.advance(Duration.ofSeconds(60));
            assertEquals(2, cache.sweepExpired());

            cache.put("t1", "lazy-key", v1, Duration.ofSeconds(2), Duration.ZERO);
            clock.advance(Duration.ofSeconds(3));
            assertEquals(null, cache.get("t1", "lazy-key"));

            MetricsSnapshot snap = coordinator.metricsSnapshot();
            // 2 initial misses + 1 hit + 10 stale-if-error responses = 13 total incoming requests
            assertEquals(13L, snap.totalIncomingRequests());
            assertEquals(1L, snap.freshHits());
            assertEquals(10L, snap.staleResponses());
            assertEquals(2L, snap.cacheMisses()); // Crucial: the 10 STALE_HITs are NOT also counted as cacheMisses!
            assertEquals(3L, snap.singleflightLeaders());
            assertEquals(9L, snap.singleflightFollowers());
            assertEquals(9L, snap.coalescedRequests());
            assertEquals(3L, snap.originFetchAttempts());
            assertEquals(2L, snap.successfulOriginFetches());
            assertEquals(1L, snap.failedOriginFetches());
            assertEquals(2L, snap.lruEvictions());
            assertEquals(2L, snap.activeExpirations());
            assertEquals(1L, snap.lazyExpirations());
            assertEquals(0, snap.activeOriginOperations());
            assertTrue(snap.peakOriginConcurrency() >= 1);
            assertEquals(13L, snap.successLatency().count());
            assertEquals(0L, snap.rejectionLatency().count());
            assertEquals(1.0, snap.successRate(), 1e-9);
            assertEquals(0.0, snap.rejectionRate(), 1e-9);

            TenantMetricsSnapshot t1 = snap.perTenant().get("t1");
            assertEquals(13L, t1.totalIncomingRequests());
            assertEquals(10L, t1.staleResponses());
            assertEquals(9L, t1.coalescedRequests());
        }
    }

    @Test
    void separateRejectionAndSuccessLatenciesRecordedForRateLimitedAndOverloadedRequests() {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .tenantRateLimitPolicy("t1", RateLimitPolicy.of(1, 0.001))
                .build();
        FakeOriginLoader origin = new FakeOriginLoader()
                .stubSuccess("t1", "k", "ok".getBytes(StandardCharsets.UTF_8));

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(cache, origin, coordConfig)) {
            cache.addTenant("t1", 4);

            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "k").status());
            assertEquals(GetOutcome.Status.RATE_LIMITED, coordinator.get("t1", "k").status());
            assertEquals(GetOutcome.Status.UNKNOWN_TENANT, coordinator.get("missing", "k").status());

            MetricsSnapshot snap = coordinator.metricsSnapshot();
            assertEquals(3L, snap.totalIncomingRequests());
            assertEquals(1L, snap.successfulResponses());
            assertEquals(1L, snap.rateLimitedRequests());
            assertEquals(1L, snap.unknownTenantRequests());
            assertEquals(1L, snap.successLatency().count());
            assertEquals(1L, snap.rejectionLatency().count());
        }
    }
}
