package com.rahulreigns.surgeshield.demo;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DemoApiServerTest {

    @Test
    @Timeout(15)
    void healthScenariosAndStaticTraversalGuardBehaveSafely(@TempDir Path tempDir) throws Exception {
        Path webRoot = tempDir.resolve("dist");
        Files.createDirectories(webRoot);
        Files.writeString(webRoot.resolve("index.html"), "<html><body>SurgeShield Demo</body></html>");
        Files.writeString(tempDir.resolve("secret.txt"), "top-secret");

        Path prerecordedFile = tempDir.resolve("bench.json");
        Files.writeString(prerecordedFile, "{\"summaries\":[]}");

        DemoConfig config = DemoConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .staticDir(webRoot)
                .prerecordedResultsPath(prerecordedFile)
                .build();

        try (DemoApiServer server = new DemoApiServer(config);
             HttpClient http = HttpClient.newHttpClient()) {
            server.start();
            URI base = URI.create("http://127.0.0.1:" + server.port());

            HttpResponse<String> health = http.send(
                    HttpRequest.newBuilder(base.resolve("/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());
            assertTrue(health.body().contains("\"status\": \"UP\""));
            assertTrue(health.body().contains("\"publicRawTcpExposed\": false"));

            HttpResponse<String> prerecorded = http.send(
                    HttpRequest.newBuilder(base.resolve("/api/prerecorded")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, prerecorded.statusCode());
            assertTrue(prerecorded.body().contains("\"prerecorded\": true"));

            HttpResponse<String> scenarios = http.send(
                    HttpRequest.newBuilder(base.resolve("/api/scenarios")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, scenarios.statusCode());
            for (SimulationScenario s : SimulationScenario.values()) {
                assertTrue(scenarios.body().contains(s.id()), "Missing scenario: " + s.id());
            }

            HttpResponse<String> index = http.send(
                    HttpRequest.newBuilder(base.resolve("/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, index.statusCode());
            assertTrue(index.body().contains("SurgeShield Demo"));

            HttpResponse<String> traversal = http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/../secret.txt")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, traversal.statusCode());
        }
    }

    @Test
    @Timeout(15)
    void simulateRejectsUnsafeBoundsArbitraryOriginUrlsAndOversizedPayloads() throws Exception {
        DemoConfig config = DemoConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .maxRequestBodyBytes(512)
                .build();

        try (DemoApiServer server = new DemoApiServer(config);
             HttpClient http = HttpClient.newHttpClient()) {
            server.start();
            URI simUri = URI.create("http://127.0.0.1:" + server.port() + "/api/simulate");

            // Arbitrary origin URL rejected cleanly
            HttpResponse<String> urlInjection = postJson(http, simUri,
                    "{\"scenario\":\"HOT_KEY_STAMPEDE\",\"originUrl\":\"http://169.254.169.254/latest\"}");
            assertEquals(400, urlInjection.statusCode());
            assertTrue(urlInjection.body().contains("arbitrary origin URLs cannot be supplied"));

            // Out-of-bounds concurrentClients & requestVolume rejected cleanly
            HttpResponse<String> tooManyClients = postJson(http, simUri,
                    "{\"scenario\":\"HOT_KEY_STAMPEDE\",\"concurrentClients\":5000}");
            assertEquals(400, tooManyClients.statusCode());

            HttpResponse<String> tooManyRequests = postJson(http, simUri,
                    "{\"scenario\":\"TRAFFIC_SURGE\",\"requestVolume\":100000}");
            assertEquals(400, tooManyRequests.statusCode());

            // Method check
            HttpResponse<String> wrongMethod = http.send(
                    HttpRequest.newBuilder(simUri).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, wrongMethod.statusCode());

            // Oversized JSON body rejected before full parsing
            String huge = "{\"scenario\":\"TRAFFIC_SURGE\",\"padding\":\"" + "x".repeat(600) + "\"}";
            HttpResponse<String> tooLarge = postJson(http, simUri, huge);
            assertEquals(413, tooLarge.statusCode());
        }
    }

    @Test
    @Timeout(15)
    void concurrentSessionLimitAndExecutionTimeoutProtectServer() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        SimulationRunner realRunner = new SimulationRunner();
        DemoApiServer.SimulationExecutor slowStub = request -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return realRunner.run(request);
        };

        DemoConfig limitConfig = DemoConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .maxConcurrentSimulations(1)
                .simulationTimeout(Duration.ofSeconds(5))
                .build();

        try (DemoApiServer server = new DemoApiServer(limitConfig, slowStub);
             HttpClient http = HttpClient.newHttpClient();
             ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            server.start();
            URI simUri = URI.create("http://127.0.0.1:" + server.port() + "/api/simulate");
            String body = "{\"scenario\":\"HOT_KEY_STAMPEDE\",\"concurrentClients\":4,\"requestVolume\":20,\"originLatencyMs\":5}";

            Future<HttpResponse<String>> first = pool.submit(() -> postJson(http, simUri, body));
            assertTrue(entered.await(3, TimeUnit.SECONDS));

            // Second overlapping simulation must fail fast with 429 while slot is occupied
            HttpResponse<String> second = postJson(http, simUri, body);
            assertEquals(429, second.statusCode());
            assertTrue(second.body().contains("TOO_MANY_SIMULATIONS"));

            release.countDown();
            assertEquals(200, first.get(5, TimeUnit.SECONDS).statusCode());
        }

        // Verify timeout enforcement aborts hung run cleanly with 504
        DemoApiServer.SimulationExecutor hangingStub = request -> {
            Thread.sleep(5_000);
            return realRunner.run(request);
        };
        DemoConfig timeoutConfig = DemoConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .maxConcurrentSimulations(1)
                .simulationTimeout(Duration.ofSeconds(1))
                .build();
        try (DemoApiServer server = new DemoApiServer(timeoutConfig, hangingStub);
             HttpClient http = HttpClient.newHttpClient()) {
            server.start();
            URI simUri = URI.create("http://127.0.0.1:" + server.port() + "/api/simulate");
            HttpResponse<String> resp = postJson(http, simUri,
                    "{\"scenario\":\"HOT_KEY_STAMPEDE\",\"concurrentClients\":4,\"requestVolume\":20}");
            assertEquals(504, resp.statusCode());
            assertTrue(resp.body().contains("SIMULATION_TIMEOUT"));
        }
    }

    @Test
    @Timeout(30)
    void liveSimulationsCoverStampedeOutageAndMultiTenantContention() throws Exception {
        DemoConfig config = DemoConfig.builder().host("127.0.0.1").port(0).build();
        try (DemoApiServer server = new DemoApiServer(config);
             HttpClient http = HttpClient.newHttpClient()) {
            server.start();
            URI simUri = URI.create("http://127.0.0.1:" + server.port() + "/api/simulate");

            // HTTP API smoke check for live stampede comparison
            HttpResponse<String> stampedeResp = postJson(http, simUri, """
                    {
                      "scenario": "HOT_KEY_STAMPEDE",
                      "concurrentClients": 24,
                      "requestVolume": 120,
                      "originLatencyMs": 20,
                      "cacheTtlMs": 1000
                    }
                    """);
            assertEquals(200, stampedeResp.statusCode());
            assertTrue(stampedeResp.body().contains("\"prerecorded\": false"));
            assertTrue(stampedeResp.body().contains("\"Conventional LRU\""));
            assertTrue(stampedeResp.body().contains("\"Full SurgeShield\""));

            // Direct runner verification across key resilience scenarios
            SimulationRunner runner = new SimulationRunner();

            SimulationResult stampedeDirect = runner.run(new SimulationRequest(
                    SimulationScenario.HOT_KEY_STAMPEDE, 16, 80, 15, 1000, 0, 0));
            assertEquals(1, stampedeDirect.surgeShield().cacheSizeEntries());
            assertTrue(stampedeDirect.conventional().cacheSizeEntries() > 0,
                    "Conventional LRU must populate cache after initial miss wave");
            assertTrue(stampedeDirect.conventional().downstreamFetches() <= 16,
                    "Conventional LRU should only redundantly fetch the overlapping wave");
            assertEquals(1L, stampedeDirect.surgeShield().downstreamFetches());

            SimulationResult outage = runner.run(new SimulationRequest(
                    SimulationScenario.DOWNSTREAM_OUTAGE, 12, 120, 10, 80, 500, 0));
            assertTrue(outage.surgeShield().staleResponses() > 0);
            assertTrue(outage.surgeShield().availabilityPct() > outage.conventional().availabilityPct());

            SimulationResult contention = runner.run(new SimulationRequest(
                    SimulationScenario.MULTI_TENANT_CONTENTION, 16, 240, 15, 2000, 0, 0));
            assertNotNull(contention.surgeShield().perTenant().get("noisy"));
            assertNotNull(contention.surgeShield().perTenant().get("normal-1"));
            assertTrue(contention.surgeShield().perTenant().get("noisy").rateLimitedRequests() > 0);
            assertEquals(0L, contention.surgeShield().perTenant().get("normal-1").rejectedResponses());

            for (SimulationScenario scenario : new SimulationScenario[]{
                    SimulationScenario.TRAFFIC_SURGE,
                    SimulationScenario.SIMULTANEOUS_EXPIRATION,
                    SimulationScenario.SLOW_DOWNSTREAM}) {
                SimulationResult res = runner.run(new SimulationRequest(
                        scenario, 16, 120, 20, 120, 0, 0));
                assertTrue(res.surgeShield().incomingRequests() == 120);
                assertTrue(res.surgeShield().downstreamFetches() <= res.conventional().downstreamFetches());
            }
        }
    }

    private static HttpResponse<String> postJson(HttpClient client, URI uri, String json) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
