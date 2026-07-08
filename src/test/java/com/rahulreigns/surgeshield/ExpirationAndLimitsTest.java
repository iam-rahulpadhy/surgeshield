package com.rahulreigns.surgeshield;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExpirationAndLimitsTest {

    private static CacheConfig manualSweepConfig(CacheConfig.Builder builder) {
        return builder.sweepInterval(Duration.ZERO).build();
    }

    @Test
    void freshnessAndHardExpirationBoundariesWithStaleRetention() {
        FakeTimeSource clock = new FakeTimeSource(1_000L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder()
                .defaultFreshTtl(Duration.ofSeconds(10))
                .defaultStaleRetention(Duration.ofSeconds(20)));

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("t", 4);
            engine.put("t", "k", "v", Duration.ofNanos(100), Duration.ofNanos(200));

            // 1ns before freshness deadline -> FRESH
            clock.advanceNanos(99);
            assertEquals("v", engine.get("t", "k"));
            CacheEntryView<String> freshView = engine.inspect("t", "k");
            assertEquals(EntryState.FRESH, freshView.state());
            assertEquals("v", freshView.value());

            // Exact freshness boundary -> STALE; get() returns null without destroying retained entry
            clock.advanceNanos(1);
            assertNull(engine.get("t", "k"));
            assertEquals(1, engine.tenantSize("t"));
            CacheEntryView<String> staleView = engine.inspect("t", "k");
            assertEquals(EntryState.STALE, staleView.state());
            assertEquals("v", staleView.value());

            // 1ns before hard-expiration boundary -> still STALE
            clock.advanceNanos(199);
            assertNull(engine.get("t", "k"));
            assertEquals(EntryState.STALE, engine.inspect("t", "k").state());

            // Exact hard-expiration boundary -> HARD_EXPIRED, removed lazily, never returned
            clock.advanceNanos(1);
            assertNull(engine.get("t", "k"));
            assertEquals(0, engine.tenantSize("t"));

            // Put again and verify inspect() also lazily removes hard-expired entries with null value
            engine.put("t", "k2", "v2", Duration.ofNanos(50), Duration.ofNanos(50));
            clock.advanceNanos(100);
            CacheEntryView<String> hardExpired = engine.inspect("t", "k2");
            assertEquals(EntryState.HARD_EXPIRED, hardExpired.state());
            assertNull(hardExpired.value());
            assertEquals(0, engine.tenantSize("t"));
            assertEquals(EntryState.ABSENT, engine.inspect("t", "k2").state());
            engine.requireTenant("t").verifyInvariants();
        }
    }

    @Test
    void zeroStaleRetentionSkipsStaleStateDirectlyToHardExpired() {
        FakeTimeSource clock = new FakeTimeSource(5_000L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder());

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("strict", 2);
            engine.put("strict", "k", "v", Duration.ofNanos(50));

            clock.advanceNanos(49);
            assertEquals("v", engine.get("strict", "k"));

            clock.advanceNanos(1);
            CacheEntryView<String> view = engine.inspect("strict", "k");
            assertEquals(EntryState.HARD_EXPIRED, view.state());
            assertNull(view.value());
            assertEquals(0, engine.tenantSize("strict"));
        }
    }

    @Test
    void monotonicWraparoundAcrossLongMaxValuePreservesBoundaries() {
        FakeTimeSource clock = new FakeTimeSource(Long.MAX_VALUE - 50);
        CacheConfig config = manualSweepConfig(CacheConfig.builder());

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("wrap", 2);
            engine.put("wrap", "k", "val", Duration.ofNanos(100), Duration.ofNanos(100));

            // Advances across Long.MAX_VALUE into negative signed long range
            clock.advanceNanos(99);
            assertEquals(EntryState.FRESH, engine.inspect("wrap", "k").state());
            assertEquals("val", engine.get("wrap", "k"));

            clock.advanceNanos(1);
            assertNull(engine.get("wrap", "k"));
            assertEquals(EntryState.STALE, engine.inspect("wrap", "k").state());

            clock.advanceNanos(99);
            assertEquals(EntryState.STALE, engine.inspect("wrap", "k").state());

            clock.advanceNanos(1);
            assertEquals(EntryState.HARD_EXPIRED, engine.inspect("wrap", "k").state());
            assertEquals(0, engine.tenantSize("wrap"));
        }
    }

    @Test
    void staleGetDoesNotPromoteStaleEntryAheadOfFreshEntries() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder());

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("t", 2);
            TenantCache<String, String> cache = engine.requireTenant("t");

            cache.put("stale-candidate", "old", Duration.ofSeconds(1), Duration.ofSeconds(60));
            cache.put("fresh-entry", "new", Duration.ofSeconds(30), Duration.ofSeconds(60));
            assertEquals(List.of("fresh-entry", "stale-candidate"), cache.keysInMruOrder());

            clock.advance(Duration.ofSeconds(2));
            // Missed stale lookup must not promote "stale-candidate"
            assertNull(cache.get("stale-candidate"));
            assertEquals(List.of("fresh-entry", "stale-candidate"), cache.keysInMruOrder());

            // New insert evicts LRU "stale-candidate", preserving "fresh-entry"
            cache.put("third", "val3", Duration.ofSeconds(30));
            assertEquals("new", cache.get("fresh-entry"));
            assertEquals("val3", cache.get("third"));
            assertEquals(EntryState.ABSENT, cache.inspect("stale-candidate").state());
            cache.verifyInvariants();
        }
    }

    @Test
    void boundedActiveSweepEventuallyInspectsAllEntriesAndPreservesStaleData() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder().sweepBatchSize(3));

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("t", 10);
            TenantCache<String, String> cache = engine.requireTenant("t");

            // Insert 6 short hard-expiring keys, 2 stale-retained keys, and 2 long fresh keys
            for (int i = 0; i < 6; i++) {
                cache.put("exp-" + i, "v" + i, Duration.ofSeconds(5), Duration.ZERO);
            }
            cache.put("stale-1", "s1", Duration.ofSeconds(5), Duration.ofSeconds(60));
            cache.put("stale-2", "s2", Duration.ofSeconds(5), Duration.ofSeconds(60));
            cache.put("fresh-1", "f1", Duration.ofSeconds(120), Duration.ZERO);
            cache.put("fresh-2", "f2", Duration.ofSeconds(120), Duration.ZERO);

            clock.advance(Duration.ofSeconds(10));
            assertEquals(10, cache.size());

            // Each sweep inspects at most batchSize (3) entries
            int removedPass1 = engine.sweepExpired();
            assertTrue(removedPass1 <= 3);

            // Repeated sweeps rotate across the full list and clear all 6 hard-expired entries
            int totalRemoved = removedPass1;
            for (int pass = 0; pass < 4; pass++) {
                totalRemoved += engine.sweepExpired();
            }
            assertEquals(6, totalRemoved);
            assertEquals(4, cache.size());
            assertEquals(EntryState.STALE, cache.inspect("stale-1").state());
            assertEquals(EntryState.STALE, cache.inspect("stale-2").state());
            assertEquals("f1", cache.get("fresh-1"));
            assertEquals("f2", cache.get("fresh-2"));
            cache.verifyInvariants();
        }
    }

    @Test
    void activeSweepDoesNotDeleteNewerReplacementOfExpiredEntry() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder().sweepBatchSize(2));

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("t", 4);
            engine.put("t", "k1", "old-1", Duration.ofSeconds(5));
            engine.put("t", "k2", "old-2", Duration.ofSeconds(5));
            engine.put("t", "k3", "old-3", Duration.ofSeconds(5));

            clock.advance(Duration.ofSeconds(10));
            // Overwrite k2 with a fresh value before the sweeper reaches it
            engine.put("t", "k2", "new-2", Duration.ofSeconds(30));

            int removed = 0;
            for (int i = 0; i < 3; i++) {
                removed += engine.sweepExpired();
            }
            assertEquals(2, removed);
            assertEquals(1, engine.tenantSize("t"));
            assertEquals("new-2", engine.get("t", "k2"));
            assertEquals(EntryState.ABSENT, engine.inspect("t", "k1").state());
            assertEquals(EntryState.ABSENT, engine.inspect("t", "k3").state());
            engine.requireTenant("t").verifyInvariants();
        }
    }

    @Test
    void insertionReclaimsHardExpiredEntryBeforeEvictingUsefulEntries() {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder());

        try (CacheEngine<String, String> engine = new CacheEngine<>(config, clock)) {
            engine.addTenant("t", 3);
            // MRU -> LRU order after inserts: k3 (fresh), k2 (short expired), k1 (stale retained)
            engine.put("t", "k1", "stale-useful", Duration.ofSeconds(5), Duration.ofSeconds(60));
            engine.put("t", "k2", "hard-expired", Duration.ofSeconds(5), Duration.ZERO);
            engine.put("t", "k3", "fresh-useful", Duration.ofSeconds(60), Duration.ZERO);

            clock.advance(Duration.ofSeconds(10));

            // Inserting k4 at full capacity reclaims k2 instead of evicting k1 (LRU)
            engine.put("t", "k4", "new-entry", Duration.ofSeconds(60));

            assertEquals(3, engine.tenantSize("t"));
            assertEquals(EntryState.ABSENT, engine.inspect("t", "k2").state());
            assertEquals(EntryState.STALE, engine.inspect("t", "k1").state());
            assertEquals("fresh-useful", engine.get("t", "k3"));
            assertEquals("new-entry", engine.get("t", "k4"));
            engine.requireTenant("t").verifyInvariants();
        }
    }

    @Test
    @Timeout(5)
    void scheduledSweeperRunsPeriodicallySurvivesTaskExceptionsAndShutsDownCleanly() throws Exception {
        AtomicInteger runs = new AtomicInteger();
        CountDownLatch faultInjected = new CountDownLatch(1);
        CountDownLatch recoveredAfterFault = new CountDownLatch(1);
        List<Throwable> errors = new ArrayList<>();

        try (ExpirationSweeper sweeper = new ExpirationSweeper(
                TimeUnit.MILLISECONDS.toNanos(15),
                () -> {
                    int call = runs.incrementAndGet();
                    if (call == 1) {
                        faultInjected.countDown();
                        throw new IllegalStateException("simulated sweep failure");
                    }
                    if (call >= 3) {
                        recoveredAfterFault.countDown();
                    }
                    return 0;
                },
                errors::add)) {
            assertTrue(faultInjected.await(3, TimeUnit.SECONDS));
            assertTrue(recoveredAfterFault.await(3, TimeUnit.SECONDS));
            assertEquals(1, errors.size());
            assertFalse(sweeper.isClosed());
        }

        // Now verify CacheEngine's real ScheduledExecutorService sweeper and shutdown
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig config = CacheConfig.builder()
                .sweepInterval(Duration.ofMillis(15))
                .sweepBatchSize(10)
                .build();
        CacheEngine<String, String> engine = new CacheEngine<>(config, clock);
        engine.addTenant("auto", 4);
        engine.put("auto", "ephemeral", "v", Duration.ofSeconds(5));
        clock.advance(Duration.ofSeconds(10));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (engine.tenantSize("auto") > 0 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(0, engine.tenantSize("auto"));

        engine.close();
        engine.close(); // idempotent
        assertTrue(engine.isClosed());
        assertTrue(engine.isSweeperTerminated());
        assertThrows(IllegalStateException.class, () -> engine.addTenant("after-close", 2));
        assertThrows(IllegalStateException.class, engine::sweepExpired);
    }

    @Test
    void invalidTtlAndConfigBoundsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().maxTenants(0).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().maxEntriesPerTenant(0).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().maxTotalEntries(0).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().maxKeyBytes(0).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().maxValueBytes(0).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().sweepBatchSize(0).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().sweepInterval(Duration.ofMillis(-1)).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder().minFreshTtl(Duration.ZERO).build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder()
                .minFreshTtl(Duration.ofSeconds(10))
                .maxFreshTtl(Duration.ofSeconds(5))
                .build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder()
                .minFreshTtl(Duration.ofSeconds(5))
                .defaultFreshTtl(Duration.ofSeconds(2))
                .build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder()
                .maxStaleRetention(Duration.ofSeconds(-1))
                .build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder()
                .maxStaleRetention(Duration.ofSeconds(5))
                .defaultStaleRetention(Duration.ofSeconds(10))
                .build());
        assertThrows(IllegalArgumentException.class, () -> CacheConfig.builder()
                .maxFreshTtl(Duration.ofDays(365 * 200))
                .maxStaleRetention(Duration.ofDays(365 * 200))
                .build());

        CacheConfig bounded = manualSweepConfig(CacheConfig.builder()
                .minFreshTtl(Duration.ofMillis(100))
                .maxFreshTtl(Duration.ofSeconds(10))
                .maxStaleRetention(Duration.ofSeconds(20))
                .defaultFreshTtl(Duration.ofSeconds(1)));

        try (CacheEngine<String, String> engine = new CacheEngine<>(bounded)) {
            assertThrows(IllegalArgumentException.class, () ->
                    engine.addTenant("too-short", 2, Duration.ofMillis(50), Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.addTenant("too-long", 2, Duration.ofSeconds(11), Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.addTenant("bad-stale", 2, Duration.ofSeconds(1), Duration.ofSeconds(21)));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.addTenant("neg-stale", 2, Duration.ofSeconds(1), Duration.ofMillis(-1)));

            engine.addTenant("valid", 2);
            assertThrows(IllegalArgumentException.class, () ->
                    engine.put("valid", "k", "v", Duration.ofMillis(50), Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.put("valid", "k", "v", Duration.ofSeconds(11), Duration.ZERO));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.put("valid", "k", "v", Duration.ofSeconds(1), Duration.ofSeconds(21)));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.put("valid", "k", "v", Duration.ofSeconds(1), Duration.ofMillis(-5)));
            assertThrows(IllegalArgumentException.class, () ->
                    engine.put("valid", "k", "v", Duration.ofDays(365_000), Duration.ZERO));
        }
    }

    @Test
    void oversizedKeysAndValuesAreRejectedWithoutEvictingExistingEntries() {
        CacheConfig config = manualSweepConfig(CacheConfig.builder()
                .maxKeyBytes(8)
                .maxValueBytes(16));

        try (CacheEngine<String, String> engine = new CacheEngine<>(config)) {
            engine.addTenant("t", 1);
            engine.put("t", "ok-key", "ok-value");

            // 9-byte ASCII key exceeds 8-byte limit
            ResourceLimitException keyEx = assertThrows(ResourceLimitException.class,
                    () -> engine.put("t", "123456789", "v"));
            assertEquals(ResourceLimitException.LimitType.MAX_KEY_SIZE, keyEx.getLimitType());

            // Multi-byte UTF-8 key: 3 emojis = 12 bytes > 8 bytes
            assertThrows(ResourceLimitException.class, () -> engine.put("t", "\uD83D\uDE00\uD83D\uDE00\uD83D\uDE00", "v"));
            assertThrows(ResourceLimitException.class, () -> engine.get("t", "123456789"));
            assertThrows(ResourceLimitException.class, () -> engine.drop("t", "123456789"));

            // 17-byte value exceeds 16-byte limit
            ResourceLimitException valEx = assertThrows(ResourceLimitException.class,
                    () -> engine.put("t", "another", "12345678901234567"));
            assertEquals(ResourceLimitException.LimitType.MAX_VALUE_SIZE, valEx.getLimitType());

            // Existing entry was neither overwritten nor evicted
            assertEquals("ok-value", engine.get("t", "ok-key"));
            assertEquals(1, engine.tenantSize("t"));
        }

        // Also verify byte[] and ByteBuffer size estimation
        try (CacheEngine<byte[], ByteBuffer> binaryEngine = new CacheEngine<>(config)) {
            binaryEngine.addTenant("bin", 2);
            byte[] validKey = new byte[8];
            binaryEngine.put("bin", validKey, ByteBuffer.allocate(16));
            assertThrows(ResourceLimitException.class,
                    () -> binaryEngine.put("bin", new byte[9], ByteBuffer.allocate(4)));
            assertThrows(ResourceLimitException.class,
                    () -> binaryEngine.put("bin", new byte[4], ByteBuffer.allocate(17)));
            assertEquals(1, binaryEngine.tenantSize("bin"));
        }
    }

    @Test
    @Timeout(10)
    void tenantAndAggregateCapacityLimitsAreEnforcedAtomically() throws Exception {
        CacheConfig config = manualSweepConfig(CacheConfig.builder()
                .maxTenants(3)
                .maxEntriesPerTenant(5)
                .maxTotalEntries(10));

        try (CacheEngine<String, String> engine = new CacheEngine<>(config)) {
            ResourceLimitException perTenantEx = assertThrows(ResourceLimitException.class,
                    () -> engine.addTenant("huge", 6));
            assertEquals(ResourceLimitException.LimitType.MAX_ENTRIES_PER_TENANT, perTenantEx.getLimitType());

            engine.addTenant("t1", 5);
            engine.addTenant("t2", 4);
            assertEquals(9, engine.allocatedCapacity());

            // 9 + 2 > maxTotalEntries (10)
            ResourceLimitException budgetEx = assertThrows(ResourceLimitException.class,
                    () -> engine.addTenant("t3", 2));
            assertEquals(ResourceLimitException.LimitType.MAX_TOTAL_ENTRIES, budgetEx.getLimitType());

            // Within budget (9 + 1 == 10)
            engine.addTenant("t3", 1);
            assertEquals(10, engine.allocatedCapacity());

            // Reached maxTenants (3)
            ResourceLimitException maxTenantsEx = assertThrows(ResourceLimitException.class,
                    () -> engine.addTenant("t4", 1));
            assertEquals(ResourceLimitException.LimitType.MAX_TENANTS, maxTenantsEx.getLimitType());

            // Dropping t2 reclaims both tenant slot and 4-entry budget
            engine.dropTenant("t2");
            assertEquals(2, engine.tenantCount());
            assertEquals(6, engine.allocatedCapacity());
            engine.addTenant("t4", 4);
            assertEquals(3, engine.tenantCount());
            assertEquals(10, engine.allocatedCapacity());
        }

        // Concurrent tenant creation race must never exceed maxTenants
        CacheConfig raceConfig = manualSweepConfig(CacheConfig.builder().maxTenants(5));
        try (CacheEngine<String, String> raceEngine = new CacheEngine<>(raceConfig);
             ExecutorService pool = Executors.newFixedThreadPool(16)) {
            int attempts = 16;
            CyclicBarrier gate = new CyclicBarrier(attempts);
            AtomicInteger accepted = new AtomicInteger();
            AtomicInteger rejected = new AtomicInteger();
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                final String tenantName = "tenant-" + i;
                tasks.add(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    try {
                        raceEngine.addTenant(tenantName, 4);
                        accepted.incrementAndGet();
                    } catch (ResourceLimitException e) {
                        assertEquals(ResourceLimitException.LimitType.MAX_TENANTS, e.getLimitType());
                        rejected.incrementAndGet();
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
            assertEquals(5, accepted.get());
            assertEquals(attempts - 5, rejected.get());
            assertEquals(5, raceEngine.tenantCount());
        }
    }

    @Test
    @Timeout(10)
    void concurrentExpirationSweepsAndUpdatesPreserveInvariants() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig config = manualSweepConfig(CacheConfig.builder().sweepBatchSize(16));

        try (CacheEngine<Integer, String> engine = new CacheEngine<>(config, clock);
             ExecutorService pool = Executors.newFixedThreadPool(10)) {
            engine.addTenant("hot", 64);
            TenantCache<Integer, String> cache = engine.requireTenant("hot");

            int workers = 8;
            int sweepers = 2;
            CyclicBarrier startGate = new CyclicBarrier(workers + sweepers);
            List<Callable<Void>> tasks = new ArrayList<>();

            for (int w = 0; w < workers; w++) {
                final int workerId = w;
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 400; i++) {
                        int key = (workerId * 13 + i) % 100;
                        if (i % 3 == 0) {
                            Duration fresh = (key % 2 == 0) ? Duration.ofMillis(20) : Duration.ofSeconds(10);
                            Duration stale = (key % 3 == 0) ? Duration.ofMillis(50) : Duration.ZERO;
                            engine.put("hot", key, "v-" + key, fresh, stale);
                        } else if (i % 5 == 0) {
                            CacheEntryView<String> view = engine.inspect("hot", key);
                            if (view.state() == EntryState.FRESH || view.state() == EntryState.STALE) {
                                assertEquals("v-" + key, view.value());
                            } else {
                                assertNull(view.value());
                            }
                        } else {
                            String got = engine.get("hot", key);
                            if (got != null) {
                                assertEquals("v-" + key, got);
                            }
                        }
                        if (workerId == 0 && i % 40 == 0) {
                            clock.advance(Duration.ofMillis(15));
                        }
                    }
                    return null;
                });
            }

            for (int s = 0; s < sweepers; s++) {
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 150; i++) {
                        engine.sweepExpired();
                    }
                    return null;
                });
            }

            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }

            // Advance past all deadlines and sweep completely to ensure clean drain
            clock.advance(Duration.ofSeconds(30));
            for (int i = 0; i < 10; i++) {
                engine.sweepExpired();
            }
            assertEquals(0, cache.size());
            cache.verifyInvariants();
        }
    }
}
