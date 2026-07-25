package com.rahulreigns.surgeshield.coordination;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.origin.FakeOriginLoader;
import com.rahulreigns.surgeshield.origin.OriginResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CacheCoordinatorTest {

    @Test
    void readThroughFlowCachesOnlyEligibleSuccessesAndHandlesErrors() {
        CacheConfig config = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .maxKeyBytes(32)
                .maxValueBytes(16)
                .build();
        FakeOriginLoader origin = new FakeOriginLoader()
                .stubSuccess("t1", "k1", "value-1".getBytes(StandardCharsets.UTF_8))
                .stubSuccess("t1", "too-big-to-cache", "0123456789abcdefX".getBytes(StandardCharsets.UTF_8))
                .stubNotFound("t1", "missing")
                .stubTransientFailure("t1", "err-temp", 503, "unavailable")
                .stubNonRetryableFailure("t1", "err-perm", 403, "forbidden");

        try (CacheEngine<String, byte[]> cache = new CacheEngine<>(config)) {
            cache.addTenant("t1", 8);
            CacheCoordinator coordinator = new CacheCoordinator(cache, origin);

            // Invalid inputs
            assertEquals(GetOutcome.Status.INVALID_REQUEST, coordinator.get(" ", "k1").status());
            assertEquals(GetOutcome.Status.INVALID_REQUEST, coordinator.get("t1", "").status());
            assertEquals(GetOutcome.Status.UNKNOWN_TENANT, coordinator.get("unknown", "k1").status());

            // Miss -> load -> hit
            GetOutcome loaded = coordinator.get("t1", "k1");
            assertEquals(GetOutcome.Status.MISS_LOADED, loaded.status());
            assertArrayEquals("value-1".getBytes(StandardCharsets.UTF_8), loaded.value());
            assertEquals(1, origin.requestsFor("t1", "k1"));

            GetOutcome hit = coordinator.get("t1", "k1");
            assertEquals(GetOutcome.Status.HIT, hit.status());
            assertArrayEquals("value-1".getBytes(StandardCharsets.UTF_8), hit.value());
            assertEquals(1, origin.requestsFor("t1", "k1"));

            // Value exceeding maxValueBytes is returned but not cached
            GetOutcome oversized = coordinator.get("t1", "too-big-to-cache");
            assertEquals(GetOutcome.Status.MISS_LOADED, oversized.status());
            assertNull(cache.get("t1", "too-big-to-cache"));
            assertEquals(GetOutcome.Status.MISS_LOADED, coordinator.get("t1", "too-big-to-cache").status());
            assertEquals(2, origin.requestsFor("t1", "too-big-to-cache"));

            // Failures and NOT_FOUND are not cached
            assertEquals(GetOutcome.Status.NOT_FOUND, coordinator.get("t1", "missing").status());
            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, coordinator.get("t1", "err-temp").status());
            assertEquals(GetOutcome.Status.UPSTREAM_FAILURE, coordinator.get("t1", "err-perm").status());
            assertNull(cache.get("t1", "missing"));
            assertNull(cache.get("t1", "err-temp"));
            assertNull(cache.get("t1", "err-perm"));

            // Concurrent tenant drop during origin fetch returns UNKNOWN_TENANT
            origin.setDynamicHandler((tenant, key) -> {
                cache.dropTenant("t1");
                return OriginResult.success("late".getBytes(StandardCharsets.UTF_8));
            });
            assertEquals(GetOutcome.Status.UNKNOWN_TENANT, coordinator.get("t1", "k-race").status());
        }
    }
}
