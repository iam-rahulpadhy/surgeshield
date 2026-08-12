package com.rahulreigns.surgeshield.ratelimit;

import com.rahulreigns.surgeshield.FakeTimeSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenBucketRateLimiterTest {

    @Test
    void validatesPolicyInputs() {
        assertThrows(IllegalArgumentException.class, () -> RateLimitPolicy.of(0, 10.0));
        assertThrows(IllegalArgumentException.class, () -> RateLimitPolicy.of(-5, 10.0));
        assertThrows(IllegalArgumentException.class, () -> RateLimitPolicy.of(5, 0.0));
        assertThrows(IllegalArgumentException.class, () -> RateLimitPolicy.of(5, -1.0));
        assertThrows(IllegalArgumentException.class, () -> RateLimitPolicy.of(5, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> RateLimitPolicy.of(5, Double.POSITIVE_INFINITY));
    }

    @Test
    void supportsBurstRefillAndCapsTokensAtBucketCapacity() {
        FakeTimeSource clock = new FakeTimeSource(Long.MAX_VALUE - 500_000_000L);
        RateLimitPolicy policy = RateLimitPolicy.of(3, 10.0); // burst 3, 1 token per 100ms
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(
                RateLimitPolicy.unlimited(), Map.of("t1", policy), clock);

        // Initial burst of 3 succeeds immediately
        assertTrue(limiter.tryAcquire("t1"));
        assertTrue(limiter.tryAcquire("t1"));
        assertTrue(limiter.tryAcquire("t1"));
        assertFalse(limiter.tryAcquire("t1"));

        // 50ms -> 0.5 tokens (< 1.0), still rejected
        clock.advance(Duration.ofMillis(50));
        assertFalse(limiter.tryAcquire("t1"));

        // Another 50ms -> 1.0 token accumulated, allows 1 request
        clock.advance(Duration.ofMillis(50));
        assertTrue(limiter.tryAcquire("t1"));
        assertFalse(limiter.tryAcquire("t1"));

        // Advancing 10 seconds (even across Long.MAX_VALUE wraparound) caps at bucketCapacity=3
        clock.advance(Duration.ofSeconds(10));
        assertEquals(3.0, limiter.availableTokens("t1"), 1e-6);
        assertTrue(limiter.tryAcquire("t1"));
        assertTrue(limiter.tryAcquire("t1"));
        assertTrue(limiter.tryAcquire("t1"));
        assertFalse(limiter.tryAcquire("t1"));
    }

    @Test
    @Timeout(10)
    void concurrentConsumptionNeverOverspendsBucketTokens() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        int capacity = 25;
        int callers = 100;
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(
                RateLimitPolicy.of(capacity, 1.0), Map.of(), clock);

        CyclicBarrier gate = new CyclicBarrier(callers);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(callers);
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    if (limiter.tryAcquire("hot-tenant")) {
                        allowed.incrementAndGet();
                    } else {
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        }

        assertEquals(capacity, allowed.get());
        assertEquals(callers - capacity, rejected.get());
        assertEquals(0.0, limiter.availableTokens("hot-tenant"), 1e-6);
    }

    @Test
    void tenantRateLimitsAreStrictlyIsolated() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(
                RateLimitPolicy.unlimited(),
                Map.of(
                        "noisy", RateLimitPolicy.of(2, 1.0),
                        "normal", RateLimitPolicy.of(4, 1.0)),
                clock);

        // Exhaust noisy tenant
        assertTrue(limiter.tryAcquire("noisy"));
        assertTrue(limiter.tryAcquire("noisy"));
        assertFalse(limiter.tryAcquire("noisy"));

        // Normal and unlimited tenants remain completely unaffected
        for (int i = 0; i < 4; i++) {
            assertTrue(limiter.tryAcquire("normal"));
        }
        assertFalse(limiter.tryAcquire("normal"));

        for (int i = 0; i < 20; i++) {
            assertTrue(limiter.tryAcquire("vip"));
        }
    }
}
