package com.rahulreigns.surgeshield.resilience;

import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DownstreamConcurrencyLimiterTest {

    @Test
    @Timeout(5)
    void enforcesGlobalAndPerTenantLimitsAndPreventsTenantMonopolization() throws Exception {
        CoordinatorConfig config = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(4)
                .defaultTenantMaxConcurrentFetches(2)
                .permitAcquireTimeout(Duration.ofMillis(40))
                .build();
        DownstreamConcurrencyLimiter limiter = new DownstreamConcurrencyLimiter(config);

        // Tenant A acquires its 2 per-tenant permits (leaving 2 global permits free)
        DownstreamConcurrencyLimiter.Permit a1 = limiter.tryAcquire("tenant-a").orElseThrow();
        DownstreamConcurrencyLimiter.Permit a2 = limiter.tryAcquire("tenant-a").orElseThrow();
        assertEquals(2, limiter.activePermits());
        assertEquals(2, limiter.availableGlobalPermits());
        assertEquals(0, limiter.availableTenantPermits("tenant-a"));

        // Additional Tenant A request must wait on Tenant A's semaphore WITHOUT consuming global permits
        CountDownLatch waiterEntered = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<DownstreamConcurrencyLimiter.Permit>> waiterA = pool.submit(() -> {
                waiterEntered.countDown();
                return limiter.tryAcquire("tenant-a");
            });
            assertTrue(waiterEntered.await(2, TimeUnit.SECONDS));

            // Tenant B must still immediately acquire both of its permits (2 global left)
            DownstreamConcurrencyLimiter.Permit b1 = limiter.tryAcquire("tenant-b").orElseThrow();
            DownstreamConcurrencyLimiter.Permit b2 = limiter.tryAcquire("tenant-b").orElseThrow();
            assertEquals(4, limiter.activePermits());
            assertEquals(0, limiter.availableGlobalPermits());

            // Tenant C cannot acquire global permit -> rejects cleanly without leaking tenant-c permit!
            assertTrue(limiter.tryAcquire("tenant-c").isEmpty());
            assertEquals(2, limiter.availableTenantPermits("tenant-c"));

            // Waiter A times out without acquiring
            assertTrue(waiterA.get(3, TimeUnit.SECONDS).isEmpty());

            b1.close();
            b2.close();
        }

        // Double close on permit is idempotent and never inflates permit count
        a1.close();
        a1.close();
        a2.close();

        assertEquals(0, limiter.activePermits());
        assertEquals(4, limiter.availableGlobalPermits());
        assertEquals(2, limiter.availableTenantPermits("tenant-a"));
        assertEquals(2, limiter.availableTenantPermits("tenant-b"));
        assertEquals(4, limiter.peakActivePermits());
    }

    @Test
    @Timeout(5)
    void boundsConcurrentWaitersAndAllowsZeroWaitFailFast() throws Exception {
        CoordinatorConfig zeroWaitConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(1)
                .defaultTenantMaxConcurrentFetches(1)
                .permitAcquireTimeout(Duration.ZERO)
                .build();
        DownstreamConcurrencyLimiter zeroWaitLimiter = new DownstreamConcurrencyLimiter(zeroWaitConfig);
        try (DownstreamConcurrencyLimiter.Permit p = zeroWaitLimiter.tryAcquire("t1").orElseThrow()) {
            assertFalse(zeroWaitLimiter.tryAcquire("t1").isPresent());
            assertFalse(zeroWaitLimiter.tryAcquire("t2").isPresent());
        }
        assertEquals(1, zeroWaitLimiter.availableGlobalPermits());

        // Bounded waiter queue
        CoordinatorConfig waiterCapConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(1)
                .defaultTenantMaxConcurrentFetches(5)
                .permitAcquireTimeout(Duration.ofSeconds(2))
                .maxConcurrentOriginWaiters(1)
                .build();
        DownstreamConcurrencyLimiter boundedLimiter = new DownstreamConcurrencyLimiter(waiterCapConfig);
        try (DownstreamConcurrencyLimiter.Permit held = boundedLimiter.tryAcquire("t1").orElseThrow();
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Optional<DownstreamConcurrencyLimiter.Permit>> waiter1 =
                    pool.submit(() -> boundedLimiter.tryAcquire("t1"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (boundedLimiter.waitingAcquires() < 1 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(1, boundedLimiter.waitingAcquires());

            // 2nd waiter exceeds maxConcurrentOriginWaiters=1 and fails immediately without waiting
            assertTrue(boundedLimiter.tryAcquire("t1").isEmpty());
            held.close();
            assertTrue(waiter1.get(2, TimeUnit.SECONDS).isPresent());
            waiter1.get().orElseThrow().close();
        }
        assertEquals(1, boundedLimiter.availableGlobalPermits());
        assertEquals(0, boundedLimiter.waitingAcquires());
    }
}
