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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CacheEngineTest {

    @Test
    void tenantIsolationAndIndependentCapacities() {
        CacheEngine<String, String> engine = new CacheEngine<>();
        engine.addTenant("alpha", 2);
        engine.addTenant("beta", 4);

        assertEquals(2, engine.tenantCount());
        assertTrue(engine.hasTenant("alpha"));
        assertTrue(engine.hasTenant("beta"));
        assertEquals(Set.of("alpha", "beta"), engine.tenantNames());

        // Same keys map to isolated namespaces
        engine.put("alpha", "k1", "alpha-1");
        engine.put("alpha", "k2", "alpha-2");
        engine.put("beta", "k1", "beta-1");
        engine.put("beta", "k2", "beta-2");
        engine.put("beta", "k3", "beta-3");
        engine.put("beta", "k4", "beta-4");

        // Trigger eviction in alpha (capacity 2); beta (capacity 4) must be untouched
        engine.put("alpha", "k3", "alpha-3");
        assertNull(engine.get("alpha", "k1"));
        assertEquals("alpha-2", engine.get("alpha", "k2"));
        assertEquals("alpha-3", engine.get("alpha", "k3"));
        assertEquals(2, engine.tenantSize("alpha"));

        assertEquals("beta-1", engine.get("beta", "k1"));
        assertEquals("beta-2", engine.get("beta", "k2"));
        assertEquals("beta-3", engine.get("beta", "k3"));
        assertEquals("beta-4", engine.get("beta", "k4"));
        assertEquals(4, engine.tenantSize("beta"));

        // Clearing alpha does not affect beta
        engine.clearTenant("alpha");
        assertEquals(0, engine.tenantSize("alpha"));
        assertEquals(4, engine.tenantSize("beta"));
        assertEquals("beta-1", engine.get("beta", "k1"));

        engine.requireTenant("alpha").verifyInvariants();
        engine.requireTenant("beta").verifyInvariants();
    }

    @Test
    void validationAndExplicitBehaviorForUnknownAndDuplicateTenants() {
        CacheEngine<String, String> engine = new CacheEngine<>();

        // Invalid tenant names
        for (String badName : new String[]{null, "", "   ", "\t\n"}) {
            assertThrows(IllegalArgumentException.class, () -> engine.addTenant(badName, 2));
            assertThrows(IllegalArgumentException.class, () -> engine.getTenant(badName));
            assertThrows(IllegalArgumentException.class, () -> engine.requireTenant(badName));
            assertThrows(IllegalArgumentException.class, () -> engine.dropTenant(badName));
            assertThrows(IllegalArgumentException.class, () -> engine.hasTenant(badName));
            assertThrows(IllegalArgumentException.class, () -> engine.get(badName, "k"));
            assertThrows(IllegalArgumentException.class, () -> engine.put(badName, "k", "v"));
            assertThrows(IllegalArgumentException.class, () -> engine.put(badName, "k", "v", Duration.ofSeconds(1)));
            assertThrows(IllegalArgumentException.class, () -> engine.drop(badName, "k"));
            assertThrows(IllegalArgumentException.class, () -> engine.clearTenant(badName));
            assertThrows(IllegalArgumentException.class, () -> engine.tenantSize(badName));
        }

        // Invalid capacities
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant("zero", 0));
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant("negative", -10));
        assertThrows(IllegalArgumentException.class, () -> engine.addTenant("min", Integer.MIN_VALUE));

        // Unknown tenant behavior
        assertNull(engine.getTenant("missing"));
        assertFalse(engine.hasTenant("missing"));
        UnknownTenantException ex = assertThrows(UnknownTenantException.class, () -> engine.requireTenant("missing"));
        assertEquals("missing", ex.getTenantName());
        assertThrows(UnknownTenantException.class, () -> engine.get("missing", "k"));
        assertThrows(UnknownTenantException.class, () -> engine.put("missing", "k", "v"));
        assertThrows(UnknownTenantException.class, () -> engine.put("missing", "k", "v", Duration.ofSeconds(2)));
        assertThrows(UnknownTenantException.class, () -> engine.drop("missing", "k"));
        assertThrows(UnknownTenantException.class, () -> engine.clearTenant("missing"));
        assertThrows(UnknownTenantException.class, () -> engine.tenantSize("missing"));
        engine.dropTenant("missing"); // safely no-op

        // Duplicate registration must fail and leave original tenant data intact
        engine.addTenant("alpha", 2);
        engine.put("alpha", "k", "v1");
        assertThrows(IllegalStateException.class, () -> engine.addTenant("alpha", 10));
        assertEquals("v1", engine.get("alpha", "k"));
        assertEquals(2, engine.requireTenant("alpha").capacity());
    }

    @Test
    void droppingTenantInvalidatesOutstandingReferencesAndAllowsCleanReregistration() {
        CacheEngine<String, String> engine = new CacheEngine<>();
        engine.addTenant("alpha", 2);
        TenantCache<String, String> oldRef = engine.requireTenant("alpha");
        oldRef.put("k", "value");
        assertTrue(oldRef.isActive());

        engine.dropTenant("alpha");

        assertNull(engine.getTenant("alpha"));
        assertFalse(engine.hasTenant("alpha"));
        assertEquals(0, engine.tenantCount());
        assertThrows(UnknownTenantException.class, () -> engine.get("alpha", "k"));

        // Outstanding reference is cleared and rejects subsequent cache operations
        assertFalse(oldRef.isActive());
        assertEquals(0, oldRef.size());
        oldRef.verifyInvariants();
        assertThrows(IllegalStateException.class, () -> oldRef.get("k"));
        assertThrows(IllegalStateException.class, () -> oldRef.put("k2", "v2"));
        assertThrows(IllegalStateException.class, () -> oldRef.drop("k"));
        assertThrows(IllegalStateException.class, oldRef::clear);

        // Re-registering yields an independent, active cache instance
        engine.addTenant("alpha", 3);
        TenantCache<String, String> newRef = engine.requireTenant("alpha");
        assertNotSame(oldRef, newRef);
        assertTrue(newRef.isActive());
        assertEquals(0, newRef.size());
        newRef.put("k", "fresh");
        assertEquals("fresh", engine.get("alpha", "k"));
        newRef.verifyInvariants();
    }

    @Test
    @Timeout(10)
    void concurrentTenantRegistrationCreatesExactlyOneInstance() throws Exception {
        int threads = 20;
        CacheEngine<String, String> engine = new CacheEngine<>();
        CyclicBarrier startGate = new CyclicBarrier(threads);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger duplicates = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    try {
                        engine.addTenant("shared-tenant", 8);
                        successes.incrementAndGet();
                    } catch (IllegalStateException e) {
                        duplicates.incrementAndGet();
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        }

        assertEquals(1, successes.get());
        assertEquals(threads - 1, duplicates.get());
        assertEquals(1, engine.tenantCount());

        TenantCache<String, String> registered = engine.requireTenant("shared-tenant");
        assertSame(registered, engine.getTenant("shared-tenant"));
        assertEquals(8, registered.capacity());
        assertTrue(registered.isActive());
    }

    @Test
    @Timeout(10)
    void independentTenantsDoNotBlockEachOther() throws Exception {
        CacheEngine<Object, String> engine = new CacheEngine<>();
        engine.addTenant("tenant-a", 4);
        engine.addTenant("tenant-b", 4);

        CountDownLatch insideTenantALock = new CountDownLatch(1);
        CountDownLatch releaseTenantALock = new CountDownLatch(1);

        Object blockingKey = new Object() {
            @Override
            public int hashCode() {
                insideTenantALock.countDown();
                try {
                    if (!releaseTenantALock.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting to release Tenant A lock");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return 1;
            }
        };

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> tenantAFuture = pool.submit(() -> engine.put("tenant-a", blockingKey, "slow-val"));
            assertTrue(insideTenantALock.await(5, TimeUnit.SECONDS), "Tenant A did not enter lock");

            // While Tenant A holds its lock, Tenant B and tenant registration must proceed without blocking
            Future<?> tenantBFuture = pool.submit(() -> {
                engine.put("tenant-b", "k1", "v1");
                assertEquals("v1", engine.get("tenant-b", "k1"));
                assertEquals(1, engine.tenantSize("tenant-b"));
                engine.addTenant("tenant-c", 2);
                engine.put("tenant-c", "k2", "v2");
                assertEquals("v2", engine.get("tenant-c", "k2"));
            });
            tenantBFuture.get(3, TimeUnit.SECONDS);

            releaseTenantALock.countDown();
            tenantAFuture.get(3, TimeUnit.SECONDS);
        }

        assertEquals("slow-val", engine.get("tenant-a", blockingKey));
        engine.requireTenant("tenant-a").verifyInvariants();
        engine.requireTenant("tenant-b").verifyInvariants();
        engine.requireTenant("tenant-c").verifyInvariants();
    }

    @Test
    @Timeout(10)
    void concurrentMultiTenantOperationsAndLifecycleMaintainIsolation() throws Exception {
        int tenantCount = 4;
        int workersPerTenant = 3;
        int totalThreads = tenantCount * workersPerTenant + 1;
        CacheEngine<Integer, String> engine = new CacheEngine<>();
        for (int t = 0; t < tenantCount; t++) {
            engine.addTenant("tenant-" + t, 16);
        }

        CyclicBarrier startGate = new CyclicBarrier(totalThreads);
        try (ExecutorService pool = Executors.newFixedThreadPool(totalThreads)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < tenantCount; t++) {
                final String tenant = "tenant-" + t;
                for (int w = 0; w < workersPerTenant; w++) {
                    tasks.add(() -> {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < 400; i++) {
                            int key = i % 32;
                            String expected = tenant + ":" + key;
                            if (i % 4 == 0) {
                                engine.put(tenant, key, expected);
                            } else if (i % 7 == 0) {
                                engine.drop(tenant, key);
                            } else {
                                String val = engine.get(tenant, key);
                                if (val != null) {
                                    assertEquals(expected, val);
                                }
                            }
                        }
                        return null;
                    });
                }
            }

            // Concurrent transient tenant churn must not disrupt existing tenants
            tasks.add(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                for (int i = 0; i < 50; i++) {
                    String tempName = "ephemeral-" + (i % 5);
                    engine.addTenant(tempName, 4);
                    engine.put(tempName, i, "temp-" + i);
                    assertEquals("temp-" + i, engine.get(tempName, i));
                    engine.dropTenant(tempName);
                }
                return null;
            });

            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get();
            }
        }

        assertEquals(tenantCount, engine.tenantCount());
        for (int t = 0; t < tenantCount; t++) {
            TenantCache<Integer, String> cache = engine.requireTenant("tenant-" + t);
            assertTrue(cache.size() <= 16);
            cache.verifyInvariants();
        }
    }
}
