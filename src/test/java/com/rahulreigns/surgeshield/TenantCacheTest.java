package com.rahulreigns.surgeshield;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TenantCacheTest {

    private static final Duration LONG_TTL = Duration.ofMinutes(5);

    @Test
    void singleThreadedPutGetOverwriteAndLruEviction() {
        TenantCache<Integer, String> cache = new TenantCache<>(3, LONG_TTL);

        cache.put(1, "one");
        cache.put(2, "two");
        cache.put(3, "three");
        assertEquals(3, cache.size());
        assertEquals(3, cache.capacity());
        assertEquals(List.of(3, 2, 1), cache.keysInMruOrder());
        cache.verifyInvariants();

        // Reading 1 promotes it to MRU -> [1, 3, 2]
        assertEquals("one", cache.get(1));
        assertEquals(List.of(1, 3, 2), cache.keysInMruOrder());

        // Overwriting 2 updates value and promotes it to MRU -> [2, 1, 3]
        cache.put(2, "two-updated");
        assertEquals(3, cache.size());
        assertEquals(List.of(2, 1, 3), cache.keysInMruOrder());

        // Inserting 4 evicts 3 (LRU) -> [4, 2, 1]
        cache.put(4, "four");
        assertEquals(3, cache.size());
        assertNull(cache.get(3));
        assertEquals("two-updated", cache.get(2));
        assertEquals("one", cache.get(1));
        assertEquals("four", cache.get(4));
        cache.verifyInvariants();
    }

    @Test
    void capacityOneCacheBehavesCorrectly() {
        TenantCache<String, String> cache = new TenantCache<>(1, LONG_TTL);

        cache.put("a", "1");
        assertEquals(1, cache.size());
        assertEquals("1", cache.get("a"));
        cache.verifyInvariants();

        cache.put("a", "1b");
        assertEquals(1, cache.size());
        assertEquals("1b", cache.get("a"));
        cache.verifyInvariants();

        cache.put("b", "2");
        assertEquals(1, cache.size());
        assertNull(cache.get("a"));
        assertEquals("2", cache.get("b"));
        cache.verifyInvariants();

        cache.drop("b");
        assertEquals(0, cache.size());
        assertNull(cache.get("b"));
        cache.verifyInvariants();
    }

    @Test
    void dropAndClearReclaimCapacityAndMaintainInvariants() {
        TenantCache<Integer, String> cache = new TenantCache<>(3, LONG_TTL);
        cache.put(1, "A");
        cache.put(2, "B");
        cache.put(3, "C");

        cache.drop(2);
        assertEquals(2, cache.size());
        assertNull(cache.get(2));
        assertEquals(List.of(3, 1), cache.keysInMruOrder());
        cache.verifyInvariants();

        // Dropping absent key is a safe no-op
        cache.drop(999);
        assertEquals(2, cache.size());
        cache.verifyInvariants();

        // Freed slot accommodates key 4 without evicting key 1
        cache.put(4, "D");
        assertEquals(3, cache.size());
        assertEquals("A", cache.get(1));
        assertEquals("C", cache.get(3));
        assertEquals("D", cache.get(4));
        cache.verifyInvariants();

        cache.clear();
        assertEquals(0, cache.size());
        assertTrue(cache.keysInMruOrder().isEmpty());
        assertNull(cache.get(1));
        cache.verifyInvariants();

        // Reusable after clear
        cache.put(10, "X");
        assertEquals(1, cache.size());
        assertEquals("X", cache.get(10));
        cache.verifyInvariants();
    }

    @Test
    void lazyTtlExpirationRemovesExpiredEntryAndFreesCapacity() throws InterruptedException {
        TenantCache<Integer, String> cache = new TenantCache<>(2, LONG_TTL);
        cache.put(1, "short", Duration.ofMillis(30));
        cache.put(2, "long", LONG_TTL);

        // Wait until entry 1 has definitely crossed its 30ms deadline
        long waitDeadline = System.nanoTime() + Duration.ofMillis(80).toNanos();
        while (System.nanoTime() < waitDeadline) {
            Thread.sleep(10);
        }

        assertNull(cache.get(1));
        assertEquals(1, cache.size());
        assertEquals("long", cache.get(2));
        cache.verifyInvariants();

        cache.put(3, "fresh");
        assertEquals(2, cache.size());
        assertEquals("long", cache.get(2));
        assertEquals("fresh", cache.get(3));
        cache.verifyInvariants();
    }

    @Test
    void constructorAndMethodValidation() {
        assertThrows(IllegalArgumentException.class, () -> new TenantCache<>(0, LONG_TTL));
        assertThrows(IllegalArgumentException.class, () -> new TenantCache<>(-3, LONG_TTL));
        assertThrows(IllegalArgumentException.class, () -> new TenantCache<>(2, null));
        assertThrows(IllegalArgumentException.class, () -> new TenantCache<>(2, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new TenantCache<>(2, Duration.ofSeconds(-1)));

        TenantCache<Integer, String> cache = new TenantCache<>(2, LONG_TTL);
        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "v"));
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, null));
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", null));
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", Duration.ofMillis(-5)));
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", Duration.ofDays(365_000)));
        assertThrows(IllegalArgumentException.class, () -> cache.get(null));
        assertThrows(IllegalArgumentException.class, () -> cache.drop(null));
        cache.verifyInvariants();
    }

    @Test
    @Timeout(5)
    void lockIsReleasedWhenHashCodeThrowsDuringOperation() throws InterruptedException {
        TenantCache<Object, String> cache = new TenantCache<>(4, LONG_TTL);
        cache.put("seed", "initial");

        AtomicBoolean shouldFail = new AtomicBoolean(true);
        Object poisonKey = new Object() {
            @Override
            public int hashCode() {
                if (shouldFail.get()) {
                    throw new IllegalStateException("simulated key hashCode failure");
                }
                return 42;
            }
        };

        assertThrows(IllegalStateException.class, () -> cache.put(poisonKey, "v"));
        assertThrows(IllegalStateException.class, () -> cache.get(poisonKey));
        assertThrows(IllegalStateException.class, () -> cache.drop(poisonKey));

        // Another thread must still be able to acquire the lock immediately
        Thread other = Thread.ofPlatform().start(() -> {
            cache.put("healthy", "ok");
            assertEquals("ok", cache.get("healthy"));
        });
        other.join(2_000);
        assertFalse(other.isAlive());
        assertEquals("initial", cache.get("seed"));
        assertEquals("ok", cache.get("healthy"));
        cache.verifyInvariants();
    }

    @Test
    @Timeout(10)
    void concurrentGetAndPutPreserveCapacityAndInvariants() throws Exception {
        int capacity = 32;
        int threads = 12;
        int operationsPerThread = 500;
        TenantCache<Integer, String> cache = new TenantCache<>(capacity, LONG_TTL);

        CyclicBarrier startGate = new CyclicBarrier(threads);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int threadId = t;
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < operationsPerThread; i++) {
                        int key = (threadId * 17 + i) % 96;
                        if (i % 3 == 0) {
                            String value = "val-" + key;
                            cache.put(key, value);
                        } else {
                            String got = cache.get(key);
                            if (got != null) {
                                assertEquals("val-" + key, got);
                            }
                        }
                    }
                    return null;
                });
            }
            invokeAllAndAssertNoErrors(pool, tasks);
        }

        assertTrue(cache.size() <= capacity);
        cache.verifyInvariants();
    }

    @Test
    @Timeout(10)
    void concurrentUpdatesToSameKeyMaintainSingleEntry() throws Exception {
        int threads = 16;
        int updatesPerThread = 400;
        TenantCache<String, String> cache = new TenantCache<>(4, LONG_TTL);
        Set<String> validValues = new java.util.HashSet<>();
        for (int t = 0; t < threads; t++) {
            validValues.add("thread-" + t);
        }

        CyclicBarrier startGate = new CyclicBarrier(threads);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final String threadValue = "thread-" + t;
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < updatesPerThread; i++) {
                        cache.put("hot-key", threadValue);
                        String current = cache.get("hot-key");
                        assertTrue(current == null || validValues.contains(current));
                    }
                    return null;
                });
            }
            invokeAllAndAssertNoErrors(pool, tasks);
        }

        assertEquals(1, cache.size());
        assertEquals(List.of("hot-key"), cache.keysInMruOrder());
        assertTrue(validValues.contains(cache.get("hot-key")));
        cache.verifyInvariants();
    }

    @Test
    @Timeout(10)
    void concurrentDistinctPutsEnforceExactCapacityLimit() throws Exception {
        int capacity = 25;
        int threads = 10;
        int keysPerThread = 100;
        TenantCache<Integer, Integer> cache = new TenantCache<>(capacity, LONG_TTL);

        CyclicBarrier startGate = new CyclicBarrier(threads);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int base = t * keysPerThread;
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < keysPerThread; i++) {
                        int key = base + i;
                        cache.put(key, key * 10);
                    }
                    return null;
                });
            }
            invokeAllAndAssertNoErrors(pool, tasks);
        }

        assertEquals(capacity, cache.size());
        for (Integer key : cache.keysInMruOrder()) {
            assertEquals(key * 10, cache.get(key));
        }
        cache.verifyInvariants();
    }

    @Test
    @Timeout(10)
    void concurrentDropsClearsAndEvictionsMaintainListAndMapConsistency() throws Exception {
        int capacity = 16;
        int threads = 12;
        int iterations = 400;
        TenantCache<Integer, Integer> cache = new TenantCache<>(capacity, LONG_TTL);

        CyclicBarrier startGate = new CyclicBarrier(threads);
        CountDownLatch completed = new CountDownLatch(threads);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int role = t % 4;
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    try {
                        for (int i = 0; i < iterations; i++) {
                            int key = i % 48;
                            switch (role) {
                                case 0 -> cache.put(key, key);
                                case 1 -> {
                                    Integer val = cache.get(key);
                                    if (val != null) {
                                        assertEquals(key, val);
                                    }
                                }
                                case 2 -> cache.drop(key);
                                case 3 -> {
                                    if (i % 50 == 0) {
                                        cache.clear();
                                    } else {
                                        cache.put(key, key);
                                    }
                                    assertTrue(cache.size() <= capacity);
                                }
                            }
                        }
                    } finally {
                        completed.countDown();
                    }
                    return null;
                });
            }
            invokeAllAndAssertNoErrors(pool, tasks);
        }

        assertTrue(completed.await(1, TimeUnit.SECONDS));
        assertTrue(cache.size() <= capacity);
        cache.verifyInvariants();
    }

    private static void invokeAllAndAssertNoErrors(ExecutorService pool, List<Callable<Void>> tasks)
            throws InterruptedException, ExecutionException {
        List<Future<Void>> futures = pool.invokeAll(tasks);
        for (Future<Void> future : futures) {
            future.get();
        }
    }
}
