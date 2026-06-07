package com.rahulreigns.surgeshield;

import java.time.Duration;
import java.util.Objects;

public class Main {
    public static void main(String[] args) throws InterruptedException {
        testReadWriteAndOverwrite();
        testLruPromotionAndEviction();
        testLazyTtlExpiration();
        testDropAndCapacityRecovery();
        testTenantIsolation();
        testValidationRules();

        System.out.println("ALL TESTS PASSED.");
    }

    private static void testReadWriteAndOverwrite() {
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        engine.addTenant("basic", 2);
        TenantCache<Integer, String> cache = engine.getTenant("basic");

        cache.put(1, "A");
        cache.put(2, "B");
        assertEqual("A", cache.get(1), "basic get(1)");
        assertEqual("B", cache.get(2), "basic get(2)");

        // Overwrite existing key should update value AND promote it to MRU
        cache.put(1, "A_updated");
        assertEqual("A_updated", cache.get(1), "overwrite value");

        // Order is now MRU [1, 2] LRU -> inserting 3 must evict 2, not 1
        cache.put(3, "C");
        assertEqual(null, cache.get(2), "evict LRU after overwrite promotion");
        assertEqual("A_updated", cache.get(1), "promoted key survives");
        assertEqual("C", cache.get(3), "new key present");
        System.out.println("[PASS] Read, write & overwrite");
    }

    private static void testLruPromotionAndEviction() {
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        engine.addTenant("lru", 3);
        TenantCache<Integer, String> cache = engine.getTenant("lru");

        cache.put(1, "one");
        cache.put(2, "two");
        cache.put(3, "three"); // Order: MRU [3, 2, 1] LRU

        // Reading 1 promotes it -> Order: MRU [1, 3, 2] LRU
        assertEqual("one", cache.get(1), "get(1) before eviction");

        // Inserting 4 must evict 2 (the new LRU), keeping 1 alive
        cache.put(4, "four");
        assertEqual(null, cache.get(2), "key 2 evicted");
        assertEqual("one", cache.get(1), "key 1 survived due to get() promotion");
        assertEqual("three", cache.get(3), "key 3 survived");
        assertEqual("four", cache.get(4), "key 4 inserted");
        System.out.println("[PASS] LRU promotion & eviction");
    }

    private static void testLazyTtlExpiration() throws InterruptedException {
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        engine.addTenant("ttl", 2);
        TenantCache<Integer, String> cache = engine.getTenant("ttl");

        cache.put(10, "ephemeral", Duration.ofMillis(150));
        cache.put(20, "persistent", Duration.ofSeconds(10));

        assertEqual("ephemeral", cache.get(10), "alive before TTL");
        Thread.sleep(200);

        assertEqual(null, cache.get(10), "expired key returns null");
        assertEqual("persistent", cache.get(20), "unexpired key still alive");

        // Lazy removal of key 10 should have freed its slot (size is 1, cap is 2)
        cache.put(30, "fresh");
        assertEqual("persistent", cache.get(20), "persistent key not evicted after expired slot freed");
        assertEqual("fresh", cache.get(30), "fresh key inserted");
        System.out.println("[PASS] Lazy TTL expiration");
    }

    private static void testDropAndCapacityRecovery() {
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        engine.addTenant("drop", 2);
        TenantCache<Integer, String> cache = engine.getTenant("drop");

        cache.put(1, "A");
        cache.put(2, "B");

        cache.drop(1);
        assertEqual(null, cache.get(1), "dropped key is gone");

        // Dropping missing or already-dropped keys must not throw
        cache.drop(1);
        cache.drop(999);

        // Slot freed by drop(1) should allow inserting 3 without evicting 2
        cache.put(3, "C");
        assertEqual("B", cache.get(2), "key 2 preserved after drop freed capacity");
        assertEqual("C", cache.get(3), "key 3 inserted");
        System.out.println("[PASS] Explicit drop & capacity recovery");
    }

    private static void testTenantIsolation() {
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        engine.addTenant("alpha", 2);
        engine.addTenant("beta", 2);

        TenantCache<Integer, String> alpha = engine.getTenant("alpha");
        TenantCache<Integer, String> beta = engine.getTenant("beta");

        alpha.put(1, "from-alpha");
        beta.put(1, "from-beta");

        assertEqual("from-alpha", alpha.get(1), "alpha isolated read");
        assertEqual("from-beta", beta.get(1), "beta isolated read");

        engine.dropTenant("alpha");
        assertEqual(null, engine.getTenant("alpha"), "dropped tenant returns null");
        assertEqual("from-beta", engine.getTenant("beta").get(1), "beta unaffected by dropping alpha");

        // Dropping an absent tenant must safely no-op
        engine.dropTenant("ghost");
        System.out.println("[PASS] Multi-tenant isolation");
    }

    private static void testValidationRules() {
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant(null, 2), "null tenant name");
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant("   ", 2), "blank tenant name");
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant("zero", 0), "zero capacity");
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant("neg", -5), "negative capacity");

        engine.addTenant("valid", 2);
        assertThrows(IllegalStateException.class, () -> engine.addTenant("valid", 2), "duplicate tenant");

        TenantCache<Integer, String> cache = engine.getTenant("valid");
        assertThrows(IllegalArgumentException.class, () -> cache.put(null, "v"), "null key in put");
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, null), "null value in put");
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", null), "null ttl");
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", Duration.ZERO), "zero ttl");
        assertThrows(IllegalArgumentException.class, () -> cache.put(1, "v", Duration.ofSeconds(-1)), "negative ttl");
        assertThrows(IllegalArgumentException.class, () -> cache.get(null), "null key in get");
        assertThrows(IllegalArgumentException.class, () -> cache.drop(null), "null key in drop");
        System.out.println("[PASS] Validation rules");
    }

    private static void assertEqual(Object expected, Object actual, String testName) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("FAILED [" + testName + "] -> expected: " + expected + ", got: " + actual);
        }
    }

    private static void assertThrows(Class<? extends Throwable> expected, Runnable action, String testName) {
        try {
            action.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                return;
            }
            throw new AssertionError("FAILED [" + testName + "] -> expected " + expected.getSimpleName()
                    + ", got " + t.getClass().getSimpleName());
        }
        throw new AssertionError("FAILED [" + testName + "] -> expected " + expected.getSimpleName()
                + ", but nothing was thrown");
    }
}