package com.rahulreigns.surgeshield.coordination;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.origin.OriginResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SingleflightCoordinatorTest {

    @Test
    @Timeout(10)
    void overlappingSameKeyMissesCoalesceToSingleOriginRequestWithoutFollowerPermitUsage() throws Exception {
        int callers = 250;
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        // Global limit = 1 and zero wait proves followers do NOT consume downstream permits
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(1)
                .defaultTenantMaxConcurrentFetches(1)
                .permitAcquireTimeout(Duration.ZERO)
                .followerWaitTimeout(Duration.ofSeconds(5))
                .build();

        AtomicInteger originCalls = new AtomicInteger();
        CountDownLatch leaderInOrigin = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        byte[] expectedBytes = "coalesced-payload".getBytes(StandardCharsets.UTF_8);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         originCalls.incrementAndGet();
                         leaderInOrigin.countDown();
                         try {
                             assertTrue(releaseOrigin.await(5, TimeUnit.SECONDS));
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         }
                         return OriginResult.success(expectedBytes);
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("portal", 16);
            CyclicBarrier startGate = new CyclicBarrier(callers);
            List<Callable<GetOutcome>> tasks = new ArrayList<>(callers);
            for (int i = 0; i < callers; i++) {
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return coordinator.get("portal", "hot-result");
                });
            }

            List<Future<GetOutcome>> futures = new ArrayList<>(callers);
            for (Callable<GetOutcome> task : tasks) {
                futures.add(pool.submit(task));
            }

            assertTrue(leaderInOrigin.await(5, TimeUnit.SECONDS));
            // Wait deterministically until all 249 followers are genuinely waiting on the shared future
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (coordinator.inFlightDependents("portal", "hot-result") < callers - 1
                    && System.nanoTime() < waitDeadline) {
                Thread.onSpinWait();
            }
            assertEquals(callers - 1, coordinator.inFlightDependents("portal", "hot-result"));
            releaseOrigin.countDown();

            int loadedOrHit = 0;
            for (Future<GetOutcome> f : futures) {
                GetOutcome outcome = f.get(5, TimeUnit.SECONDS);
                assertTrue(outcome.status() == GetOutcome.Status.MISS_LOADED
                        || outcome.status() == GetOutcome.Status.HIT);
                assertArrayEquals(expectedBytes, outcome.value());
                loadedOrHit++;
            }

            assertEquals(callers, loadedOrHit);
            assertEquals(1, originCalls.get());
            assertEquals(0, coordinator.inFlightCount());
            assertEquals(1, coordinator.concurrencyLimiter().availableGlobalPermits());
            assertEquals(0, coordinator.concurrencyLimiter().activePermits());
        }
    }

    @Test
    @Timeout(10)
    void unrelatedKeysAndDifferentTenantsFetchConcurrentlyInIsolation() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(8)
                .defaultTenantMaxConcurrentFetches(4)
                .build();

        // Barrier of 2 proves both keys genuinely execute at the origin simultaneously
        CyclicBarrier twoWayOriginOverlap = new CyclicBarrier(2);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         try {
                             twoWayOriginOverlap.await(3, TimeUnit.SECONDS);
                         } catch (Exception e) {
                             throw new AssertionError("Origin fetches did not overlap concurrently", e);
                         }
                         return OriginResult.success((tenant + ":" + key).getBytes(StandardCharsets.UTF_8));
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);
            cache.addTenant("t2", 8);

            // 1. Unrelated keys within the same tenant
            Future<GetOutcome> k1 = pool.submit(() -> coordinator.get("t1", "key-a"));
            Future<GetOutcome> k2 = pool.submit(() -> coordinator.get("t1", "key-b"));
            assertArrayEquals("t1:key-a".getBytes(StandardCharsets.UTF_8), k1.get(5, TimeUnit.SECONDS).value());
            assertArrayEquals("t1:key-b".getBytes(StandardCharsets.UTF_8), k2.get(5, TimeUnit.SECONDS).value());

            // 2. Identical key across distinct tenants remains strictly isolated
            twoWayOriginOverlap.reset();
            Future<GetOutcome> t1Same = pool.submit(() -> coordinator.get("t1", "shared-key"));
            Future<GetOutcome> t2Same = pool.submit(() -> coordinator.get("t2", "shared-key"));
            assertArrayEquals("t1:shared-key".getBytes(StandardCharsets.UTF_8),
                    t1Same.get(5, TimeUnit.SECONDS).value());
            assertArrayEquals("t2:shared-key".getBytes(StandardCharsets.UTF_8),
                    t2Same.get(5, TimeUnit.SECONDS).value());
        }
    }

    @Test
    @Timeout(10)
    void failuresReachAllFollowersCleanUpInFlightStateAndAllowCleanRetry() throws Exception {
        int callers = 50;
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(4)
                .defaultTenantMaxConcurrentFetches(2)
                .build();

        AtomicInteger attempt = new AtomicInteger();
        CountDownLatch firstLeaderInside = new CountDownLatch(1);
        CountDownLatch releaseFirstAttempt = new CountDownLatch(1);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         int call = attempt.incrementAndGet();
                         if (call == 1) {
                             firstLeaderInside.countDown();
                             try {
                                 releaseFirstAttempt.await(5, TimeUnit.SECONDS);
                             } catch (InterruptedException e) {
                                 Thread.currentThread().interrupt();
                             }
                             throw new IllegalStateException("simulated downstream crash");
                         }
                         return OriginResult.success("recovered-value".getBytes(StandardCharsets.UTF_8));
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);
            CyclicBarrier gate = new CyclicBarrier(callers);
            List<Future<GetOutcome>> futures = new ArrayList<>(callers);
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return coordinator.get("t1", "flaky");
                }));
            }

            assertTrue(firstLeaderInside.await(3, TimeUnit.SECONDS));
            long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (coordinator.inFlightDependents("t1", "flaky") < callers - 1
                    && System.nanoTime() < waitDeadline) {
                Thread.onSpinWait();
            }
            assertEquals(callers - 1, coordinator.inFlightDependents("t1", "flaky"));
            releaseFirstAttempt.countDown();

            for (Future<GetOutcome> f : futures) {
                GetOutcome out = f.get(5, TimeUnit.SECONDS);
                assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, out.status());
            }

            assertEquals(1, attempt.get());
            assertEquals(0, coordinator.inFlightCount());
            assertEquals(4, coordinator.concurrencyLimiter().availableGlobalPermits());
            assertEquals(2, coordinator.concurrencyLimiter().availableTenantPermits("t1"));

            // Subsequent request must retry cleanly and succeed
            GetOutcome retry = coordinator.get("t1", "flaky");
            assertEquals(GetOutcome.Status.MISS_LOADED, retry.status());
            assertArrayEquals("recovered-value".getBytes(StandardCharsets.UTF_8), retry.value());
            assertEquals(2, attempt.get());
        }
    }

    @Test
    @Timeout(10)
    void followerTimeoutDoesNotCancelSharedOperationAndRecoversOriginTimeoutPermits() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig followerTimeoutConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(2)
                .defaultTenantMaxConcurrentFetches(2)
                .followerWaitTimeout(Duration.ofMillis(60))
                .originFetchTimeout(Duration.ofSeconds(3))
                .build();

        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         leaderEntered.countDown();
                         try {
                             releaseLeader.await(5, TimeUnit.SECONDS);
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         }
                         return OriginResult.success("shared-ok".getBytes(StandardCharsets.UTF_8));
                     },
                     followerTimeoutConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);

            Future<GetOutcome> leaderFuture = pool.submit(() -> coordinator.get("t1", "slow-shared"));
            assertTrue(leaderEntered.await(3, TimeUnit.SECONDS));

            // Follower 1 joins and hits followerWaitTimeout while leader stays in origin
            GetOutcome follower1Timeout = coordinator.get("t1", "slow-shared");
            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, follower1Timeout.status());
            assertEquals(1, coordinator.inFlightCount());

            // Follower 2 joins the STILL-ACTIVE shared future; releasing origin completes both
            Future<GetOutcome> follower2Future = pool.submit(() -> coordinator.get("t1", "slow-shared"));
            Thread.sleep(15);
            releaseLeader.countDown();

            GetOutcome leaderOutcome = leaderFuture.get(3, TimeUnit.SECONDS);
            GetOutcome follower2Outcome = follower2Future.get(3, TimeUnit.SECONDS);
            assertEquals(GetOutcome.Status.MISS_LOADED, leaderOutcome.status());
            assertEquals(GetOutcome.Status.MISS_LOADED, follower2Outcome.status());
            assertArrayEquals("shared-ok".getBytes(StandardCharsets.UTF_8), follower2Outcome.value());
            assertEquals(0, coordinator.inFlightCount());
            assertEquals(2, coordinator.concurrencyLimiter().availableGlobalPermits());
        }

        // Also test originFetchTimeout recovery of semaphore permits
        CoordinatorConfig originTimeoutConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(1)
                .defaultTenantMaxConcurrentFetches(1)
                .originFetchTimeout(Duration.ofMillis(60))
                .build();
        AtomicInteger calls = new AtomicInteger();
        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator timeoutCoord = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         if (calls.incrementAndGet() == 1) {
                             try {
                                 Thread.sleep(5_000);
                             } catch (InterruptedException e) {
                                 Thread.currentThread().interrupt();
                             }
                         }
                         return OriginResult.success("fast-after-timeout".getBytes(StandardCharsets.UTF_8));
                     },
                     originTimeoutConfig)) {

            cache.addTenant("t1", 4);
            GetOutcome timedOut = timeoutCoord.get("t1", "k1");
            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, timedOut.status());
            assertEquals(0, timeoutCoord.inFlightCount());
            assertEquals(1, timeoutCoord.concurrencyLimiter().availableGlobalPermits());

            // Permit was recovered so next request succeeds immediately
            GetOutcome next = timeoutCoord.get("t1", "k1");
            assertEquals(GetOutcome.Status.MISS_LOADED, next.status());
            assertArrayEquals("fast-after-timeout".getBytes(StandardCharsets.UTF_8), next.value());
        }
    }

    @Test
    @Timeout(10)
    void downstreamConcurrencyLimitIsNeverExceededUnderConcurrentUniqueKeyLoad() throws Exception {
        int globalLimit = 3;
        int requests = 24;
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(globalLimit)
                .defaultTenantMaxConcurrentFetches(10)
                .permitAcquireTimeout(Duration.ofMillis(15))
                .build();

        AtomicInteger activeInOrigin = new AtomicInteger();
        AtomicInteger maxObservedInOrigin = new AtomicInteger();

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         int active = activeInOrigin.incrementAndGet();
                         maxObservedInOrigin.accumulateAndGet(active, Math::max);
                         try {
                             Thread.sleep(60);
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         } finally {
                             activeInOrigin.decrementAndGet();
                         }
                         return OriginResult.success(key.getBytes(StandardCharsets.UTF_8));
                     },
                     coordConfig);
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 64);
            CyclicBarrier gate = new CyclicBarrier(requests);
            List<Future<GetOutcome>> futures = new ArrayList<>(requests);
            for (int i = 0; i < requests; i++) {
                final String key = "unique-" + i;
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return coordinator.get("t1", key);
                }));
            }

            int loaded = 0;
            int overloaded = 0;
            for (Future<GetOutcome> f : futures) {
                GetOutcome out = f.get(5, TimeUnit.SECONDS);
                if (out.status() == GetOutcome.Status.MISS_LOADED) {
                    loaded++;
                } else {
                    assertEquals(GetOutcome.Status.OVERLOADED, out.status());
                    overloaded++;
                }
            }

            assertTrue(maxObservedInOrigin.get() <= globalLimit,
                    "Observed " + maxObservedInOrigin.get() + " concurrent origin calls > " + globalLimit);
            assertTrue(loaded > 0);
            assertTrue(overloaded > 0);
            assertEquals(globalLimit, coordinator.concurrencyLimiter().availableGlobalPermits());
            assertEquals(0, coordinator.inFlightCount());
        }
    }

    @Test
    @Timeout(10)
    void oldInFlightFetchDoesNotOverwriteNewerValueOrResurrectDroppedData() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();

        // Case A: Newer authoritative write occurs during origin fetch
        CountDownLatch inOriginA = new CountDownLatch(1);
        CountDownLatch releaseOriginA = new CountDownLatch(1);
        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         inOriginA.countDown();
                         try {
                             releaseOriginA.await(5, TimeUnit.SECONDS);
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         }
                         return OriginResult.success("stale-from-origin".getBytes(StandardCharsets.UTF_8));
                     });
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);
            Future<GetOutcome> slowFetch = pool.submit(() -> coordinator.get("t1", "k1"));
            assertTrue(inOriginA.await(3, TimeUnit.SECONDS));

            // Newer authoritative value written while origin fetch is in flight
            cache.put("t1", "k1", "newer-authoritative".getBytes(StandardCharsets.UTF_8));
            releaseOriginA.countDown();

            GetOutcome result = slowFetch.get(3, TimeUnit.SECONDS);
            assertArrayEquals("newer-authoritative".getBytes(StandardCharsets.UTF_8), result.value());
            assertArrayEquals("newer-authoritative".getBytes(StandardCharsets.UTF_8), cache.get("t1", "k1"));
        }

        // Case B: Key dropped (invalidated) during origin fetch must not be resurrected
        CountDownLatch inOriginB = new CountDownLatch(1);
        CountDownLatch releaseOriginB = new CountDownLatch(1);
        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             CacheCoordinator coordinator = new CacheCoordinator(
                     cache,
                     (tenant, key) -> {
                         inOriginB.countDown();
                         try {
                             releaseOriginB.await(5, TimeUnit.SECONDS);
                         } catch (InterruptedException e) {
                             Thread.currentThread().interrupt();
                         }
                         return OriginResult.success("resurrected-data".getBytes(StandardCharsets.UTF_8));
                     });
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            cache.addTenant("t1", 8);
            Future<GetOutcome> slowFetch = pool.submit(() -> coordinator.get("t1", "k2"));
            assertTrue(inOriginB.await(3, TimeUnit.SECONDS));

            cache.drop("t1", "k2");
            releaseOriginB.countDown();

            slowFetch.get(3, TimeUnit.SECONDS);
            assertNull(cache.get("t1", "k2"));
        }
    }
}
