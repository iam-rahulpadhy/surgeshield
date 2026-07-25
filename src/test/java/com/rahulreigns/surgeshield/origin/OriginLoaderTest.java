package com.rahulreigns.surgeshield.origin;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OriginLoaderTest {

    @Test
    void fakeOriginLoaderHandlesAllOutcomesAndCountsRequests() {
        FakeOriginLoader loader = new FakeOriginLoader()
                .stubSuccess("t1", "k-ok", "hello".getBytes(StandardCharsets.UTF_8))
                .stubNotFound("t1", "k-missing")
                .stubTransientFailure("t1", "k-temp", 503, "busy")
                .stubNonRetryableFailure("t1", "k-bad", 403, "forbidden");

        OriginResult ok = loader.load("t1", "k-ok");
        assertTrue(ok.isSuccess());
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), ok.value());

        assertTrue(loader.load("t1", "k-missing").isNotFound());
        assertTrue(loader.load("t1", "missing-unregistered-key").isNotFound());

        OriginResult transientFail = loader.load("t1", "k-temp");
        assertTrue(transientFail.isTransientFailure());
        assertEquals(503, transientFail.statusCode());

        OriginResult nonRetryable = loader.load("t1", "k-bad");
        assertEquals(OriginStatus.NON_RETRYABLE_FAILURE, nonRetryable.status());
        assertEquals(403, nonRetryable.statusCode());

        assertEquals(5, loader.totalRequests());
        assertEquals(1, loader.requestsFor("t1", "k-ok"));
    }

    @Test
    void httpOriginLoaderValidatesTrustedUris() {
        assertThrows(IllegalArgumentException.class, () -> new HttpOriginLoader(
                Map.of("t", URI.create("ftp://example.com/origin")),
                Duration.ofSeconds(1), Duration.ofSeconds(1), 1024));
        assertThrows(IllegalArgumentException.class, () -> new HttpOriginLoader(
                Map.of("t", URI.create("http://user:pass@127.0.0.1:8080/origin")),
                Duration.ofSeconds(1), Duration.ofSeconds(1), 1024));
        assertThrows(IllegalArgumentException.class, () -> new HttpOriginLoader(
                Map.of("t", URI.create("http://127.0.0.1:8080/origin")),
                Duration.ZERO, Duration.ofSeconds(1), 1024));
    }

    @Test
    void httpOriginLoaderHandlesSuccessNotFoundTransientFailuresTimeoutsAndSizeLimits() throws Exception {
        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("results", origin.baseUri()),
                     Duration.ofSeconds(2),
                     Duration.ofMillis(200),
                     64)) {

            String trickyKey = "../../admin?x=1&y=a+b c";
            byte[] payload = "rank=1\nstatus=PASS".getBytes(StandardCharsets.UTF_8);
            origin.setResource("results", trickyKey, payload);
            origin.setResource("results", "oversized", new byte[65]);
            origin.setResource("results", "recovering", "recovered".getBytes(StandardCharsets.UTF_8));

            // Special key safely URL-encoded and fetched
            OriginResult ok = loader.load("results", trickyKey);
            assertTrue(ok.isSuccess());
            assertArrayEquals(payload, ok.value());

            // Missing resource -> NOT_FOUND
            OriginResult notFound = loader.load("results", "absent");
            assertEquals(OriginStatus.NOT_FOUND, notFound.status());
            assertNull(notFound.value());

            // Oversized upstream body -> NON_RETRYABLE_FAILURE
            OriginResult tooBig = loader.load("results", "oversized");
            assertEquals(OriginStatus.NON_RETRYABLE_FAILURE, tooBig.status());

            // Temporary failures followed by recovery
            origin.failNextRequests(2, 503);
            assertEquals(OriginStatus.TRANSIENT_FAILURE, loader.load("results", "recovering").status());
            assertEquals(OriginStatus.TRANSIENT_FAILURE, loader.load("results", "recovering").status());
            OriginResult recovered = loader.load("results", "recovering");
            assertTrue(recovered.isSuccess());
            assertArrayEquals("recovered".getBytes(StandardCharsets.UTF_8), recovered.value());

            // Full outage -> TRANSIENT_FAILURE
            origin.setOutage(true, 502);
            OriginResult outage = loader.load("results", "recovering");
            assertEquals(OriginStatus.TRANSIENT_FAILURE, outage.status());
            assertEquals(502, outage.statusCode());
            origin.setOutage(false);

            // Request timeout -> TRANSIENT_FAILURE
            origin.setLatency(Duration.ofMillis(400));
            OriginResult timedOut = loader.load("results", "recovering");
            assertEquals(OriginStatus.TRANSIENT_FAILURE, timedOut.status());
            origin.setLatency(Duration.ZERO);

            // Unconfigured tenant -> NON_RETRYABLE_FAILURE
            assertEquals(OriginStatus.NON_RETRYABLE_FAILURE, loader.load("unconfigured", "k").status());

            // Closed origin server -> connection refused -> TRANSIENT_FAILURE
            origin.close();
            assertEquals(OriginStatus.TRANSIENT_FAILURE, loader.load("results", "recovering").status());
        }
    }
}
