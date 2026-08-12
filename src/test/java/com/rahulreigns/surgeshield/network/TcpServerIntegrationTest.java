package com.rahulreigns.surgeshield.network;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.FakeTimeSource;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.config.ServerConfig;
import com.rahulreigns.surgeshield.coordination.CacheCoordinator;
import com.rahulreigns.surgeshield.origin.HttpOriginLoader;
import com.rahulreigns.surgeshield.origin.SimulatedOriginServer;
import com.rahulreigns.surgeshield.ratelimit.RateLimitPolicy;
import com.rahulreigns.surgeshield.resilience.TenantResiliencePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TcpServerIntegrationTest {

    @Test
    @Timeout(10)
    void readThroughCachingPersistentConnectionAndSpecialPayloads() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        ServerConfig serverConfig = ServerConfig.builder().port(0).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("portal", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024 * 1024);
             TcpServer server = new TcpServer(serverConfig, new CacheCoordinator(cache, loader))) {

            cache.addTenant("portal", 16);
            byte[] multiline = "student=A\ngrade=O\nnotes=line1\r\nline2\t\0done".getBytes(StandardCharsets.UTF_8);
            origin.setResource("portal", "r-1", multiline);

            server.start();
            assertTrue(server.port() > 0);

            try (SurgeShieldClient client = new SurgeShieldClient("127.0.0.1", server.port())) {
                // PING and STATUS on persistent connection
                ProtocolResponse pong = client.ping();
                assertEquals(ResponseStatus.OK, pong.status());
                assertEquals("PONG", pong.payloadAsUtf8());

                ProtocolResponse status = client.status();
                assertEquals(ResponseStatus.OK, status.status());
                assertTrue(status.payloadAsUtf8().contains("STATUS=UP"));
                assertTrue(status.payloadAsUtf8().contains("registeredTenants=1"));

                // Miss fetches from origin and caches
                ProtocolResponse first = client.get("portal", "r-1");
                assertEquals(ResponseStatus.OK, first.status());
                assertArrayEquals(multiline, first.payload());
                assertEquals(1, origin.requestsFor("portal", "r-1"));

                // Subsequent hit served from cache without calling origin
                ProtocolResponse second = client.get("portal", "r-1");
                assertEquals(ResponseStatus.OK, second.status());
                assertArrayEquals(multiline, second.payload());
                assertEquals(1, origin.requestsFor("portal", "r-1"));

                // Missing resource returns NOT_FOUND and is not cached
                assertEquals(ResponseStatus.NOT_FOUND, client.get("portal", "no-such-key").status());
                assertEquals(ResponseStatus.NOT_FOUND, client.get("portal", "no-such-key").status());
                assertEquals(2, origin.requestsFor("portal", "no-such-key"));

                // Unknown tenant
                assertEquals(ResponseStatus.UNKNOWN_TENANT, client.get("ghost", "r-1").status());

                // Upstream failure returns UPSTREAM_ERROR and is not cached
                origin.setOutage(true, 503);
                assertEquals(ResponseStatus.UPSTREAM_ERROR, client.get("portal", "r-2").status());
                // Cached key r-1 remains a hit during outage
                assertEquals(ResponseStatus.OK, client.get("portal", "r-1").status());

                // Origin timeout over TCP returns UPSTREAM_ERROR
                origin.setOutage(false);
                origin.setResource("portal", "slow-key", "late".getBytes(StandardCharsets.UTF_8));
                origin.setLatency(Duration.ofMillis(400));
                try (HttpOriginLoader shortTimeoutLoader = new HttpOriginLoader(
                        Map.of("portal", origin.baseUri()),
                        Duration.ofMillis(200), Duration.ofMillis(100), 1024);
                     TcpServer timeoutServer = new TcpServer(
                             ServerConfig.builder().port(0).build(),
                             new CacheCoordinator(cache, shortTimeoutLoader))) {
                    timeoutServer.start();
                    try (SurgeShieldClient timeoutClient =
                                 new SurgeShieldClient("127.0.0.1", timeoutServer.port())) {
                        assertEquals(ResponseStatus.UPSTREAM_ERROR,
                                timeoutClient.get("portal", "slow-key").status());
                    }
                } finally {
                    origin.setLatency(Duration.ZERO);
                }
            }
        }
    }

    @Test
    @Timeout(10)
    void multipleConcurrentVirtualThreadClientsExecuteSimultaneously() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        ServerConfig serverConfig = ServerConfig.builder().port(0).maxActiveConnections(64).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("t1", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024 * 1024);
             TcpServer server = new TcpServer(serverConfig, new CacheCoordinator(cache, loader))) {

            cache.addTenant("t1", 64);
            for (int i = 0; i < 20; i++) {
                origin.setResource("t1", "k-" + i, ("val-" + i).getBytes(StandardCharsets.UTF_8));
            }
            server.start();

            int clients = 24;
            CyclicBarrier gate = new CyclicBarrier(clients);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (int c = 0; c < clients; c++) {
                    final int clientId = c;
                    tasks.add(() -> {
                        try (SurgeShieldClient client = new SurgeShieldClient("127.0.0.1", server.port())) {
                            gate.await(5, TimeUnit.SECONDS);
                            assertEquals("PONG", client.ping().payloadAsUtf8());
                            for (int i = 0; i < 10; i++) {
                                int keyNum = (clientId + i) % 20;
                                ProtocolResponse resp = client.get("t1", "k-" + keyNum);
                                assertEquals(ResponseStatus.OK, resp.status());
                                assertEquals("val-" + keyNum, resp.payloadAsUtf8());
                            }
                        }
                        return null;
                    });
                }
                for (Future<Void> f : pool.invokeAll(tasks)) {
                    f.get();
                }
            }
        }
    }

    @Test
    @Timeout(10)
    void rejectsOversizedPartialAndMalformedFramesSafelyWithoutDisruptingHealthyClients() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        ServerConfig serverConfig = ServerConfig.builder()
                .port(0)
                .readTimeout(Duration.ofMillis(120))
                .maxRequestBytes(256)
                .maxResponseBytes(128)
                .build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("t1", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024);
             TcpServer server = new TcpServer(serverConfig, new CacheCoordinator(cache, loader))) {

            cache.addTenant("t1", 8);
            origin.setResource("t1", "too-big-for-tcp", "x".repeat(200).getBytes(StandardCharsets.UTF_8));
            server.start();

            // 1. Oversized frame length header -> INVALID_COMMAND without crashing server
            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", server.port()), 2000);
                raw.setSoTimeout(2000);
                OutputStream out = raw.getOutputStream();
                out.write(ByteBuffer.allocate(4).putInt(100_000).array());
                out.flush();
                ProtocolResponse resp = ProtocolCodec.readResponse(raw.getInputStream(), 128);
                assertEquals(ResponseStatus.INVALID_COMMAND, resp.status());
            }

            // 2. Partial frame followed by immediate write shutdown -> INVALID_COMMAND
            try (Socket raw = new Socket()) {
                raw.connect(new InetSocketAddress("127.0.0.1", server.port()), 2000);
                raw.setSoTimeout(2000);
                OutputStream out = raw.getOutputStream();
                out.write(new byte[]{0, 0}); // truncated header
                out.flush();
                raw.shutdownOutput();
                ProtocolResponse resp = ProtocolCodec.readResponse(raw.getInputStream(), 128);
                assertEquals(ResponseStatus.INVALID_COMMAND, resp.status());
            }

            // 3. Stalled partial frame triggers readTimeout and cleans up server slot
            try (Socket stalled = new Socket()) {
                stalled.connect(new InetSocketAddress("127.0.0.1", server.port()), 2000);
                stalled.setSoTimeout(2000);
                stalled.getOutputStream().write(new byte[]{0, 0, 0, 10});
                stalled.getOutputStream().flush();
                // Server closes connection on readTimeout without sending valid frame
                assertEquals(-1, stalled.getInputStream().read());
            }

            // 4. Oversized response bounded by ServerConfig.maxResponseBytes
            try (SurgeShieldClient client = new SurgeShieldClient(
                    "127.0.0.1", server.port(), Duration.ofSeconds(2), Duration.ofSeconds(2), 256, 128)) {
                assertEquals("PONG", client.ping().payloadAsUtf8());
                ProtocolResponse boundedErr = client.get("t1", "too-big-for-tcp");
                assertEquals(ResponseStatus.INTERNAL_ERROR, boundedErr.status());
            }
        }
    }

    @Test
    @Timeout(10)
    void maxActiveConnectionsEnforcedAndPermitsReclaimedOnDisconnect() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        ServerConfig serverConfig = ServerConfig.builder()
                .port(0)
                .maxActiveConnections(2)
                .readTimeout(Duration.ofSeconds(5))
                .build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("t1", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024);
             TcpServer server = new TcpServer(serverConfig, new CacheCoordinator(cache, loader))) {

            server.start();

            SurgeShieldClient c1 = new SurgeShieldClient("127.0.0.1", server.port());
            SurgeShieldClient c2 = new SurgeShieldClient("127.0.0.1", server.port());
            assertEquals("PONG", c1.ping().payloadAsUtf8());
            assertEquals("PONG", c2.ping().payloadAsUtf8());
            assertEquals(2, server.activeConnections());

            // 3rd connection exceeds maxActiveConnections=2 and is rejected
            try (Socket rejected = new Socket()) {
                rejected.connect(new InetSocketAddress("127.0.0.1", server.port()), 2000);
                rejected.setSoTimeout(2000);
                ProtocolResponse err = ProtocolCodec.readResponse(rejected.getInputStream(), 1024);
                assertEquals(ResponseStatus.INTERNAL_ERROR, err.status());
                assertTrue(err.payloadAsUtf8().contains("capacity"));
            }

            // Closing c1 releases its permit for a new client
            c1.close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (server.activeConnections() > 1 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(1, server.activeConnections());

            try (SurgeShieldClient c3 = new SurgeShieldClient("127.0.0.1", server.port())) {
                assertEquals("PONG", c3.ping().payloadAsUtf8());
            }
            c2.close();
        }
    }

    @Test
    @Timeout(10)
    void gracefulShutdownDrainsInFlightRequestsAndClosesIdlePersistentConnectionsQuickly() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        ServerConfig serverConfig = ServerConfig.builder()
                .port(0)
                .readTimeout(Duration.ofSeconds(30))
                .shutdownGracePeriod(Duration.ofSeconds(2))
                .build();

        CountDownLatch originEntered = new CountDownLatch(1);
        CountDownLatch releaseOrigin = new CountDownLatch(1);
        CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
        cache.addTenant("slow", 4);

        CacheCoordinator coordinator = new CacheCoordinator(cache, (tenant, key) -> {
            originEntered.countDown();
            try {
                releaseOrigin.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return com.rahulreigns.surgeshield.origin.OriginResult.success(
                    "completed-before-shutdown".getBytes(StandardCharsets.UTF_8));
        });

        TcpServer server = new TcpServer(serverConfig, coordinator);
        server.start();

        try (SurgeShieldClient idleClient = new SurgeShieldClient("127.0.0.1", server.port());
             SurgeShieldClient activeClient = new SurgeShieldClient("127.0.0.1", server.port());
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {

            assertEquals("PONG", idleClient.ping().payloadAsUtf8());

            Future<ProtocolResponse> activeCall = pool.submit(() -> activeClient.get("slow", "k1"));
            assertTrue(originEntered.await(3, TimeUnit.SECONDS));

            // Initiate graceful shutdown while activeCall is mid-flight and idleClient is open
            Future<?> shutdownFuture = pool.submit(server::close);
            Thread.sleep(30);
            assertFalse(shutdownFuture.isDone(), "Server should wait for in-flight request to drain");

            // Allow in-flight origin call to complete
            releaseOrigin.countDown();
            ProtocolResponse response = activeCall.get(3, TimeUnit.SECONDS);
            assertEquals(ResponseStatus.OK, response.status());
            assertEquals("completed-before-shutdown", response.payloadAsUtf8());

            // Shutdown must complete promptly without waiting 30s for idleClient's readTimeout
            shutdownFuture.get(2, TimeUnit.SECONDS);
            assertFalse(server.isRunning());
            assertThrows(IOException.class, idleClient::ping);
        } finally {
            server.close();
            cache.close();
        }
    }

    @Test
    @Timeout(10)
    void tcpStampedeCoalescesToSingleOriginFetchAndEnforcesOverloadResponse() throws Exception {
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(2)
                .defaultTenantMaxConcurrentFetches(2)
                .permitAcquireTimeout(Duration.ZERO)
                .build();
        ServerConfig serverConfig = ServerConfig.builder()
                .port(0)
                .maxActiveConnections(256)
                .build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("results", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024 * 1024);
             CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
             TcpServer server = new TcpServer(serverConfig, coordinator)) {

            cache.addTenant("results", 128);
            origin.setResource("results", "hot-exam-key", "rank-list-2026".getBytes(StandardCharsets.UTF_8));
            origin.setLatency(Duration.ofMillis(80));
            server.start();

            // 100 concurrent TCP clients requesting the same missing key generate exactly 1 origin HTTP request
            int clients = 100;
            CyclicBarrier gate = new CyclicBarrier(clients);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<ProtocolResponse>> futures = new ArrayList<>(clients);
                for (int i = 0; i < clients; i++) {
                    futures.add(pool.submit(() -> {
                        try (SurgeShieldClient client = new SurgeShieldClient("127.0.0.1", server.port())) {
                            gate.await(5, TimeUnit.SECONDS);
                            return client.get("results", "hot-exam-key");
                        }
                    }));
                }
                for (Future<ProtocolResponse> f : futures) {
                    ProtocolResponse resp = f.get(5, TimeUnit.SECONDS);
                    assertEquals(ResponseStatus.OK, resp.status());
                    assertEquals("rank-list-2026", resp.payloadAsUtf8());
                }
            }
            assertEquals(1, origin.requestsFor("results", "hot-exam-key"));

            // Concurrent unique-key flood exceeding globalMaxConcurrentFetches=2 produces explicit OVERLOADED
            int uniqueClients = 12;
            CyclicBarrier uniqueGate = new CyclicBarrier(uniqueClients);
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<ProtocolResponse>> futures = new ArrayList<>(uniqueClients);
                for (int i = 0; i < uniqueClients; i++) {
                    final String uniqueKey = "miss-" + i;
                    origin.setResource("results", uniqueKey, uniqueKey.getBytes(StandardCharsets.UTF_8));
                    futures.add(pool.submit(() -> {
                        try (SurgeShieldClient client = new SurgeShieldClient("127.0.0.1", server.port())) {
                            uniqueGate.await(5, TimeUnit.SECONDS);
                            return client.get("results", uniqueKey);
                        }
                    }));
                }
                int overloadedCount = 0;
                for (Future<ProtocolResponse> f : futures) {
                    ProtocolResponse resp = f.get(5, TimeUnit.SECONDS);
                    if (resp.status() == ResponseStatus.OVERLOADED) {
                        overloadedCount++;
                    } else {
                        assertEquals(ResponseStatus.OK, resp.status());
                    }
                }
                assertTrue(overloadedCount > 0, "Expected some requests to be rejected with OVERLOADED");
            }
        }
    }

    @Test
    @Timeout(10)
    void tcpServerDistinguishesStaleOkAndRateLimitedResponses() throws Exception {
        FakeTimeSource clock = new FakeTimeSource(0L);
        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(Duration.ofSeconds(10))
                .defaultStaleRetention(Duration.ofSeconds(60))
                .build();
        CoordinatorConfig coordConfig = CoordinatorConfig.builder()
                .tenantResiliencePolicy("sie", TenantResiliencePolicy.staleIfErrorOnly())
                .tenantRateLimitPolicy("sie", RateLimitPolicy.of(2, 1.0))
                .build();
        ServerConfig serverConfig = ServerConfig.builder().port(0).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig, clock);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("sie", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024 * 1024);
             CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
             TcpServer server = new TcpServer(serverConfig, coordinator)) {

            cache.addTenant("sie", 16);
            origin.setResource("sie", "k1", "v-initial".getBytes(StandardCharsets.UTF_8));
            server.start();

            try (SurgeShieldClient client = new SurgeShieldClient("127.0.0.1", server.port())) {
                // 1st request: fresh OK
                ProtocolResponse fresh = client.get("sie", "k1");
                assertEquals(ResponseStatus.OK, fresh.status());
                assertEquals("v-initial", fresh.payloadAsUtf8());

                // Advance into stale window and simulate downstream outage
                clock.advance(Duration.ofSeconds(15));
                origin.setOutage(true, 503);

                // 2nd request: STALE_OK
                ProtocolResponse stale = client.get("sie", "k1");
                assertEquals(ResponseStatus.STALE_OK, stale.status());
                assertEquals("v-initial", stale.payloadAsUtf8());

                // 3rd request consumes last token (STALE_OK); 4th request is RATE_LIMITED
                assertEquals(ResponseStatus.STALE_OK, client.get("sie", "k1").status());
                ProtocolResponse limited = client.get("sie", "k1");
                assertEquals(ResponseStatus.RATE_LIMITED, limited.status());
            }
        }
    }
}
