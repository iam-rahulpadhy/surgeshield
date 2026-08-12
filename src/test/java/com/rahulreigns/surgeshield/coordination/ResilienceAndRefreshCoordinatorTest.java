package com.rahulreigns.surgeshield.coordination;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.CacheEntryView;
import com.rahulreigns.surgeshield.EntryState;
import com.rahulreigns.surgeshield.FakeTimeSource;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResilienceAndRefreshCoordinatorTest {

    private static CacheConfig staleCapableCacheConfig() {
        return CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(Duration.ofSeconds(10))
                .defaultStaleRetention(Duration.ofSeconds(50))
                .build();
    }

    @Test
    void staleIfErrorServesRetainedValueOnTransientFailureWithoutResettingDeadlines() {
        FakeTimeSource clock = new FakeTimeSource(1_000L);
        FakeOriginLoader origin = new FakeOriginLoader();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .tenantResiliencePolicy("sie", TenantResiliencePolicy.staleIfErrorOnly())
                .tenantResiliencePolicy("strict", TenantResiliencePolicy.strict())
                .build();

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(cache, origin, coordConfig)) {

            cache.addTenant("sie", 8);
            cache.addTenant("strict", 8);

            // Seed both tenants with fresh values
            origin.stubSuccess("sie", "k1", "v1-sie".getBytes(StandardCharsets.UTF_8));
            origin.stubSuccess("strict", "k1", "v1-strict".getBytes(StandardCharsets.UTF_8));
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("sie", "k1").status());
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("strict", "k1").status());

            CacheEntryView<byte[]> originalView = cache.inspect("sie", "k1");

            // Advance past freshTtl (10s), within stale retention (10s + 50s = 60s)
            clock.advance(Duration.ofSeconds(15));
            origin.stubTransientFailure("sie", "k1", 503, "downstream unavailable");
            origin.stubTransientFailure("strict", "k1", 503, "downstream unavailable");

            // Tenant with stale-if-error receives STALE_HIT; deadlines are unchanged and entry is preserved
            GetOutcome fallback = coordinator.get("sie", "k1");
            assertEquals(GetOutcome.Status.STALE_HIT, fallback.status());
            assertTrue(fallback.isStale());
            assertArrayEquals("v1-sie".getBytes(StandardCharsets.UTF_8), fallback.value());

            CacheEntryView<byte[]> afterFallback = cache.inspect("sie", "k1");
            assertEquals(EntryState.STALE, afterFallback.state());
            assertEquals(originalView.freshnessDeadlineNanos(), afterFallback.freshnessDeadlineNanos());
            assertEquals(originalView.hardExpirationDeadlineNanos(), afterFallback.hardExpirationDeadlineNanos());

            // Strict tenant rejects stale fallback
            GetOutcome strictFail = coordinator.get("strict", "k1");
            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, strictFail.status());

            // Advance past hard expiration (total 60s elapsed) -> hard-expired entry must never be returned
            clock.advance(Duration.ofSeconds(45));
            GetOutcome hardExpiredFail = coordinator.get("sie", "k1");
            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, hardExpiredFail.status());
            assertEquals(EntryState.ABSENT, cache.inspect("sie", "k1").state());
        }
    }

    @Test
    void staleIfErrorDoesNotHideConfirmedDeletionsOrNonRetryableAuthorizationErrors() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        FakeOriginLoader origin = new FakeOriginLoader();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .defaultResiliencePolicy(TenantResiliencePolicy.staleIfErrorOnly())
                .build();

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(cache, origin, coordConfig)) {

            cache.addTenant("t1", 8);
            origin.stubSuccess("t1", "deleted-key", "old-deleted".getBytes(StandardCharsets.UTF_8));
            origin.stubSuccess("t1", "forbidden-key", "old-secret".getBytes(StandardCharsets.UTF_8));
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "deleted-key").status());
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "forbidden-key").status());

            clock.advance(Duration.ofSeconds(15));
            origin.stubNotFound("t1", "deleted-key");
            origin.stubNonRetryableFailure("t1", "forbidden-key", 403, "Forbidden");

            assertEquals(GetOutcome.Status.NOT_FOUND, coordinator.get("t1", "deleted-key").status());
            assertEquals(EntryState.ABSENT, cache.inspect("t1", "deleted-key").state());

            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, coordinator.get("t1", "forbidden-key").status());
            assertEquals(EntryState.ABSENT, cache.inspect("t1", "forbidden-key").state());
        }
    }

    @Test
    @Timeout(10)
    void staleWhileRevalidateReturnsImmediatelyAndConsolidatesConcurrentBackgroundRefresh() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .defaultResiliencePolicy(TenantResiliencePolicy.staleWhileRevalidateOnly())
                .refreshFailureCooldown(Duration.ZERO)
                .build();

        AtomicInteger originCalls = new AtomicInteger();
        AtomicBoolean blockRefresh = new AtomicBoolean(false);
        CountDownLatch refreshInOrigin = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        byte[] v1 = "value-v1".getBytes(StandardCharsets.UTF_8);
        byte[] v2 = "value-v2".getBytes(StandardCharsets.UTF_8);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         int call = originCalls.incrementAndGet();
                         if (call == 1) {
                             return OriginResult.success(v1);
                         }
                         if (blockRefresh.get()) {
                             refreshInOrigin.countDown();
                             try {
                                 releaseRefresh.await(5, TimeUnit.SECONDS);
                             } catch (InterruptedException e) {
                                 Thread.currentThread().interrupt();
                             }
                         }
                         return OriginResult.success(v2);
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("swr", 8);
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("swr", "k1").status());

            // Advance into STALE window and pause the upcoming background refresh
            clock.advance(Duration.ofSeconds(15));
            blockRefresh.set(true);

            // 50 concurrent callers all receive STALE_HIT immediately while triggering only ONE refresh
            int callers = 50;
            CyclicBarrier gate = new CyclicBarrier(callers);
            List<Future<GetOutcome>> futures = new ArrayList<>(callers);
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return coordinator.get("swr", "k1");
                }));
            }
            for (Future<GetOutcome> f : futures) {
                GetOutcome outcome = f.get(5, TimeUnit.SECONDS);
                assertEquals(GetOutcome.Status.STALE_HIT, outcome.status());
                assertArrayEquals(v1, outcome.value());
            }

            assertTrue(refreshInOrigin.await(3, TimeUnit.SECONDS));
            assertEquals(2, originCalls.get()); // 1 initial miss + 1 background refresh

            releaseRefresh.countDown();
            awaitCondition(() -> coordinator.inFlightCount() == 0
                    && cache.inspect("swr", "k1").state() == EntryState.FRESH);

            GetOutcome freshHit = coordinator.get("swr", "k1");
            assertEquals(GetOutcome.Status.HIT, freshHit.status());
            assertArrayEquals(v2, freshHit.value());
            assertEquals(2, originCalls.get());
        }
    }

    @Test
    @Timeout(10)
    void failedBackgroundRefreshRetainsStaleWithinWindowAndEnforcesCooldownBackoff() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .defaultResiliencePolicy(TenantResiliencePolicy.staleWhileRevalidateOnly())
                .refreshFailureCooldown(Duration.ofSeconds(10))
                .refreshMaxBackoff(Duration.ofSeconds(40))
                .build();

        AtomicInteger originCalls = new AtomicInteger();
        AtomicBoolean failOrigin = new AtomicBoolean(false);
        byte[] v1 = "retained-v1".getBytes(StandardCharsets.UTF_8);
        byte[] v2 = "refreshed-v2".getBytes(StandardCharsets.UTF_8);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         originCalls.incrementAndGet();
                         if (failOrigin.get()) {
                             return OriginResult.transientFailure(503, "origin down");
                         }
                         return originCalls.get() == 1 ? OriginResult.success(v1) : OriginResult.success(v2);
                     },
                     coordConfig)) {

            cache.addTenant("t1", 4);
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "k").status());

            // Become stale and fail first background refresh
            clock.advance(Duration.ofSeconds(15));
            failOrigin.set(true);
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("t1", "k").status());
            awaitCondition(() -> originCalls.get() == 2 && coordinator.inFlightCount() == 0);
            assertEquals(EntryState.STALE, cache.inspect("t1", "k").state());

            // Within 10s cooldown (advance 5s) -> does NOT trigger duplicate refresh storm
            clock.advance(Duration.ofSeconds(5));
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("t1", "k").status());
            assertEquals(2, originCalls.get());

            // After 10s cooldown -> triggers refresh #2 which fails (backoff doubles to 20s)
            clock.advance(Duration.ofSeconds(5));
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("t1", "k").status());
            awaitCondition(() -> originCalls.get() == 3 && coordinator.inFlightCount() == 0);

            // At +15s (< 20s backoff) -> still suppressed
            clock.advance(Duration.ofSeconds(15));
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("t1", "k").status());
            assertEquals(3, originCalls.get());

            // At +20s -> triggers refresh #3 and recovers, resetting cooldown
            clock.advance(Duration.ofSeconds(5));
            failOrigin.set(false);
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("t1", "k").status());
            awaitCondition(() -> cache.inspect("t1", "k").state() == EntryState.FRESH);
            assertEquals(4, originCalls.get());
            assertArrayEquals(v2, coordinator.get("t1", "k").value());
        }
    }

    @Test
    @Timeout(10)
    void backgroundRefreshSharesSingleflightWithForegroundAndRespectsConcurrencyLimits() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(1)
                .defaultTenantMaxConcurrentFetches(1)
                .permitAcquireTimeout(Duration.ZERO)
                .defaultResiliencePolicy(TenantResiliencePolicy.staleWhileRevalidateOnly())
                .refreshFailureCooldown(Duration.ZERO)
                .build();

        AtomicInteger originCalls = new AtomicInteger();
        CountDownLatch slowInOrigin = new CountDownLatch(1);
        CountDownLatch releaseSlowOrigin = new CountDownLatch(1);
        byte[] v1 = "v1".getBytes(StandardCharsets.UTF_8);
        byte[] v2 = "v2".getBytes(StandardCharsets.UTF_8);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         originCalls.incrementAndGet();
                         if ("fg-hold".equals(key) || "swr-shared".equals(key)) {
                             if (originCalls.get() > 1) {
                                 slowInOrigin.countDown();
                                 try {
                                     releaseSlowOrigin.await(5, TimeUnit.SECONDS);
                                 } catch (InterruptedException e) {
                                     Thread.currentThread().interrupt();
                                 }
                                 return OriginResult.success(v2);
                             }
                         }
                         return OriginResult.success(v1);
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);
            // Seed swr-shared so it becomes stale
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "swr-shared").status());
            clock.advance(Duration.ofSeconds(15));

            // 1. Background refresh starts and blocks in origin; then entry hard-expires before it finishes;
            //    a foreground request joins the SAME background singleflight future!
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("t1", "swr-shared").status());
            assertTrue(slowInOrigin.await(3, TimeUnit.SECONDS));
            int callsBeforeFg = originCalls.get();

            // Hard-expire the stale entry while background refresh is still running
            clock.advance(Duration.ofSeconds(60));
            Future<GetOutcome> fgFollower = pool.submit(() -> coordinator.get("t1", "swr-shared"));
            awaitCondition(() -> coordinator.inFlightDependents("t1", "swr-shared") == 1);

            releaseSlowOrigin.countDown();
            GetOutcome fgResult = fgFollower.get(3, TimeUnit.SECONDS);
            assertEquals(GetOutcome.Status.MISS_LOADED, fgResult.status());
            assertArrayEquals(v2, fgResult.value());
            assertEquals(callsBeforeFg, originCalls.get()); // No duplicate origin call!
        }

        // 2. Verify background refresh respects globalMaxConcurrentFetches=1 without exceeding limit
        CountDownLatch fgPermitHeld = new CountDownLatch(1);
        CountDownLatch releaseFgPermit = new CountDownLatch(1);
        AtomicInteger concurrentOrigin = new AtomicInteger();
        AtomicInteger maxConcurrentOrigin = new AtomicInteger();

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         int active = concurrentOrigin.incrementAndGet();
                         maxConcurrentOrigin.accumulateAndGet(active, Math::max);
                         try {
                             if ("fg-hold".equals(key)) {
                                 fgPermitHeld.countDown();
                                 releaseFgPermit.await(5, TimeUnit.SECONDS);
                             }
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         } finally {
                             concurrentOrigin.decrementAndGet();
                         }
                         return OriginResult.success(v1);
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "swr-blocked").status());
            clock.advance(Duration.ofSeconds(15));

            // Occupy the single global permit with a foreground fetch
            Future<GetOutcome> holdFg = pool.submit(() -> coordinator.get("t1", "fg-hold"));
            assertTrue(fgPermitHeld.await(3, TimeUnit.SECONDS));

            // Trigger SWR while permit=0: client gets STALE_HIT, refresh respects permit limit (rejected cleanly)
            GetOutcome stale = coordinator.get("t1", "swr-blocked");
            assertEquals(GetOutcome.Status.STALE_HIT, stale.status());
            awaitCondition(() -> coordinator.inFlightCount() == 1); // Only fg-hold remains in-flight

            releaseFgPermit.countDown();
            assertEquals(GetOutcome.Status.MISS_LOADED, holdFg.get(3, TimeUnit.SECONDS).status());
            assertEquals(1, maxConcurrentOrigin.get());
            assertEquals(1, coordinator.concurrencyLimiter().availableGlobalPermits());
        }
    }

    @Test
    void rateLimitingControlsAdmissionAndGracefulShutdownTerminatesRefreshExecutor() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .tenantRateLimitPolicy("limited", RateLimitPolicy.of(2, 1.0))
                .tenantRateLimitPolicy("unbounded", RateLimitPolicy.unlimited())
                .build();
        FakeOriginLoader origin = new FakeOriginLoader()
                .stubSuccess("limited", "k", "ok".getBytes(StandardCharsets.UTF_8))
                .stubSuccess("unbounded", "k", "ok".getBytes(StandardCharsets.UTF_8));

        CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
        cache.addTenant("limited", 4);
        cache.addTenant("unbounded", 4);

        CacheCoordinator coordinator = new CacheCoordinator(cache, origin, coordConfig);
        assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("limited", "k").status());
        assertEquals(GetOutcome.Status.HIT, coordinator.get("limited", "k").status());
        assertEquals(GetOutcome.Status.RATE_LIMITED, coordinator.get("limited", "k").status());

        // Unbounded tenant unaffected
        for (int i = 0; i < 5; i++) {
            GetOutcome ok = coordinator.get("unbounded", "k");
            assertTrue(ok.status() == GetOutcome.Status.MISS_LOADED || ok.status() == GetOutcome.Status.HIT);
        }

        // Refill 1 token after 1 second
        clock.advance(Duration.ofSeconds(1));
        assertEquals(GetOutcome.Status.HIT, coordinator.get("limited", "k").status());
        assertEquals(GetOutcome.Status.RATE_LIMITED, coordinator.get("limited", "k").status());

        coordinator.close();
        assertTrue(coordinator.refreshManager().isShutdown());
        assertTrue(coordinator.refreshManager().isTerminated());
        cache.close();
    }

    @Test
    @Timeout(10)
    void boundedRefreshQueueRejectsExcessWithoutBlockingOrLeakingInFlightState() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .refreshMaxConcurrency(1)
                .refreshQueueCapacity(1)
                .defaultResiliencePolicy(TenantResiliencePolicy.staleWhileRevalidateOnly())
                .refreshFailureCooldown(Duration.ZERO)
                .build();

        CountDownLatch workerBusy = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(staleCapableCacheConfig(), clock);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         if (clock.nanoTime() > 0 && "k0".equals(key)) {
                             workerBusy.countDown();
                             try {
                                 releaseWorker.await(5, TimeUnit.SECONDS);
                             } catch (InterruptedException e) {
                                 Thread.currentThread().interrupt();
                             }
                         }
                         return OriginResult.success(("val-" + key).getBytes(StandardCharsets.UTF_8));
                     },
                     coordConfig)) {

            cache.addTenant("q", 8);
            for (int i = 0; i < 4; i++) {
                assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("q", "k" + i).status());
            }

            clock.advance(Duration.ofSeconds(15));
            // k0 occupies the 1 worker thread; k1 fills the 1-slot queue; k2 & k3 hit bounded queue rejection
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("q", "k0").status());
            assertTrue(workerBusy.await(3, TimeUnit.SECONDS));
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("q", "k1").status());
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("q", "k2").status());
            assertEquals(GetOutcome.Status.STALE_HIT, coordinator.get("q", "k3").status());

            releaseWorker.countDown();
            awaitCondition(() -> coordinator.inFlightCount() == 0);
            assertEquals(0, coordinator.refreshManager().queuedRefreshCount());
            assertEquals(EntryState.FRESH, cache.inspect("q", "k0").state());
            assertEquals(EntryState.FRESH, cache.inspect("q", "k1").state());
        }
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(condition.getAsBoolean(), "Condition did not become true within timeout");
    }
}
