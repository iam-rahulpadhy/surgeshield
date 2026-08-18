package com.rahulreigns.surgeshield.benchmark;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.config.ServerConfig;
import com.rahulreigns.surgeshield.coordination.CacheCoordinator;
import com.rahulreigns.surgeshield.metrics.BoundedLatencyHistogram;
import com.rahulreigns.surgeshield.metrics.LatencySnapshot;
import com.rahulreigns.surgeshield.metrics.MetricsSnapshot;
import com.rahulreigns.surgeshield.network.ProtocolResponse;
import com.rahulreigns.surgeshield.network.ResponseStatus;
import com.rahulreigns.surgeshield.network.SurgeShieldClient;
import com.rahulreigns.surgeshield.network.TcpServer;
import com.rahulreigns.surgeshield.origin.HttpOriginLoader;
import com.rahulreigns.surgeshield.origin.SimulatedOriginServer;
import com.rahulreigns.surgeshield.ratelimit.RateLimitPolicy;
import com.rahulreigns.surgeshield.resilience.TenantResiliencePolicy;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * End-to-end TCP load-testing harness comparing SurgeShield configurations against a
 * comparable conventional LRU baseline over loopback TCP + HTTP origin simulation.
 *
 * <p>Closed-loop virtual-thread clients record individual request monotonic round-trip latencies
 * independently from total wall-clock throughput.
 */
public final class SurgeShieldBenchmarkRunner {

    public record Options(
            int warmupTrials,
            int measuredTrials,
            int stampedeClients,
            long stampedeOriginLatencyMs,
            int expirationKeys,
            int expirationClients,
            int expirationOpsPerClient,
            int outageClients,
            long outagePhaseMillis,
            int contentionNormalClientsPerTenant,
            int contentionNoisyClients,
            int contentionNormalOps,
            int contentionNoisyOps,
            int steadyStateOpsPerClient
    ) {
        public static Options standard() {
            return new Options(
                    1, 3,
                    120, 40L,
                    30, 90, 6,
                    24, 350L,
                    6, 28, 30, 120,
                    350);
        }

        public static Options fastSmoke() {
            return new Options(
                    0, 1,
                    16, 15L,
                    6, 12, 3,
                    4, 80L,
                    2, 6, 4, 12,
                    20);
        }
    }

    private final Options options;

    public SurgeShieldBenchmarkRunner(Options options) {
        this.options = options;
    }

    public BenchmarkModels.BenchmarkReport runAll() throws Exception {
        BenchmarkModels.EnvironmentMetadata env = new BenchmarkModels.EnvironmentMetadata(
                Instant.now().toString(),
                System.getProperty("os.name") + " " + System.getProperty("os.version"),
                System.getProperty("os.arch"),
                Runtime.getRuntime().availableProcessors(),
                System.getProperty("java.version"),
                System.getProperty("java.vm.name"),
                Runtime.getRuntime().maxMemory(),
                "End-to-end TCP loopback (SurgeShieldClient -> TcpServer -> CacheCoordinator -> HttpOriginLoader -> SimulatedOriginServer). Closed-loop client threads; latency recorded per individual request with monotonic System.nanoTime() rather than wall-clock/ops; closed-loop generation is subject to coordinated omission under server stalls.");

        List<BenchmarkModels.ScenarioSummary> summaries = new ArrayList<>();
        runScenarioA(summaries);
        runScenarioB(summaries);
        runScenarioC(summaries);
        runScenarioD(summaries);
        runScenarioE(summaries);
        return new BenchmarkModels.BenchmarkReport(env, List.copyOf(summaries));
    }

    private void runScenarioA(List<BenchmarkModels.ScenarioSummary> out) throws Exception {
        int payloadSize = 1024;
        long originLatencyMs = options.stampedeOriginLatencyMs();
        List<BenchmarkConfigurationMode> modes = List.of(
                BenchmarkConfigurationMode.CONVENTIONAL_LRU,
                BenchmarkConfigurationMode.LRU_WITH_SINGLEFLIGHT,
                BenchmarkConfigurationMode.SINGLEFLIGHT_BOUNDED_CONCURRENCY,
                BenchmarkConfigurationMode.FULL_SURGESHIELD);

        Double baselineFetches = null;
        for (BenchmarkConfigurationMode mode : modes) {
            BenchmarkModels.ScenarioSummary summary = executeScenario(
                    "A",
                    "Hot-key cache stampede",
                    mode,
                    options.stampedeClients() + " concurrent clients -> 1 missing key",
                    options.stampedeClients(),
                    payloadSize,
                    originLatencyMs,
                    baselineFetches,
                    (trialIndex) -> runStampedeTrial(trialIndex, mode, options.stampedeClients(), payloadSize, originLatencyMs));
            if (mode == BenchmarkConfigurationMode.CONVENTIONAL_LRU) {
                baselineFetches = summary.meanOriginFetchAttempts();
            }
            out.add(summary);
        }
    }

    private void runScenarioB(List<BenchmarkModels.ScenarioSummary> out) throws Exception {
        int payloadSize = 1024;
        long originLatencyMs = options.stampedeOriginLatencyMs();
        List<BenchmarkConfigurationMode> modes = List.of(
                BenchmarkConfigurationMode.CONVENTIONAL_LRU,
                BenchmarkConfigurationMode.LRU_WITH_SINGLEFLIGHT,
                BenchmarkConfigurationMode.SINGLEFLIGHT_BOUNDED_CONCURRENCY,
                BenchmarkConfigurationMode.FULL_SURGESHIELD);

        Double baselineFetches = null;
        for (BenchmarkConfigurationMode mode : modes) {
            BenchmarkModels.ScenarioSummary summary = executeScenario(
                    "B",
                    "Simultaneous cache expiration",
                    mode,
                    options.expirationClients() + " clients x " + options.expirationOpsPerClient()
                            + " ops across " + options.expirationKeys() + " expired keys",
                    options.expirationClients(),
                    payloadSize,
                    originLatencyMs,
                    baselineFetches,
                    (trialIndex) -> runSimultaneousExpirationTrial(trialIndex, mode, payloadSize, originLatencyMs));
            if (mode == BenchmarkConfigurationMode.CONVENTIONAL_LRU) {
                baselineFetches = summary.meanOriginFetchAttempts();
            }
            out.add(summary);
        }
    }

    private void runScenarioC(List<BenchmarkModels.ScenarioSummary> out) throws Exception {
        int payloadSize = 512;
        long originLatencyMs = 10L;
        List<BenchmarkConfigurationMode> modes = List.of(
                BenchmarkConfigurationMode.CONVENTIONAL_LRU,
                BenchmarkConfigurationMode.FULL_SURGESHIELD);

        for (BenchmarkConfigurationMode mode : modes) {
            out.add(executeScenario(
                    "C1",
                    "Downstream outage (within stale retention window)",
                    mode,
                    options.outageClients() + " clients during HTTP 503 outage before hard expiration",
                    options.outageClients(),
                    payloadSize,
                    originLatencyMs,
                    null,
                    (trialIndex) -> runOutageTrial(trialIndex, mode, payloadSize, originLatencyMs, false)));

            out.add(executeScenario(
                    "C2",
                    "Downstream outage (after hard expiration)",
                    mode,
                    options.outageClients() + " clients during HTTP 503 outage after hard expiration",
                    options.outageClients(),
                    payloadSize,
                    originLatencyMs,
                    null,
                    (trialIndex) -> runOutageTrial(trialIndex, mode, payloadSize, originLatencyMs, true)));
        }
    }

    private void runScenarioD(List<BenchmarkModels.ScenarioSummary> out) throws Exception {
        int payloadSize = 512;
        long originLatencyMs = 25L;
        int totalClients = 3 * options.contentionNormalClientsPerTenant() + options.contentionNoisyClients();
        List<BenchmarkConfigurationMode> modes = List.of(
                BenchmarkConfigurationMode.CONVENTIONAL_LRU,
                BenchmarkConfigurationMode.FULL_SURGESHIELD);

        for (BenchmarkConfigurationMode mode : modes) {
            out.add(executeScenario(
                    "D",
                    "Multi-tenant contention",
                    mode,
                    "3 normal tenants (" + options.contentionNormalClientsPerTenant() + " clients each) vs 1 noisy surge tenant ("
                            + options.contentionNoisyClients() + " clients)",
                    totalClients,
                    payloadSize,
                    originLatencyMs,
                    null,
                    (trialIndex) -> runContentionTrial(trialIndex, mode, payloadSize, originLatencyMs)));
        }
    }

    private void runScenarioE(List<BenchmarkModels.ScenarioSummary> out) throws Exception {
        record SteadyCase(String id, String name, int clients, int hitPct, int payloadBytes, long originMs) {}
        List<SteadyCase> cases = List.of(
                new SteadyCase("E1", "Steady-state (100% hit, 32c, 256B)", 32, 100, 256, 5L),
                new SteadyCase("E2", "Steady-state (90% hit, 32c, 256B)", 32, 90, 256, 5L),
                new SteadyCase("E3", "Steady-state (100% hit, 32c, 16KB)", 32, 100, 16_384, 5L),
                new SteadyCase("E4", "Steady-state (100% hit, 64c, 256B)", 64, 100, 256, 5L));

        List<BenchmarkConfigurationMode> modes = List.of(
                BenchmarkConfigurationMode.CONVENTIONAL_LRU,
                BenchmarkConfigurationMode.FULL_SURGESHIELD);

        for (SteadyCase sc : cases) {
            int effectiveClients = options.warmupTrials() == 0 && options.measuredTrials() == 1
                    ? Math.min(8, sc.clients())
                    : sc.clients();
            for (BenchmarkConfigurationMode mode : modes) {
                out.add(executeScenario(
                        sc.id(),
                        sc.name(),
                        mode,
                        effectiveClients + " clients x " + options.steadyStateOpsPerClient() + " ops, "
                                + sc.hitPct() + "% hit ratio",
                        effectiveClients,
                        sc.payloadBytes(),
                        sc.originMs(),
                        null,
                        (trialIndex) -> runSteadyStateTrial(trialIndex, mode, effectiveClients, sc.hitPct(), sc.payloadBytes(), sc.originMs())));
            }
        }
    }

    @FunctionalInterface
    private interface TrialRunner {
        BenchmarkModels.TrialMeasurement run(int trialIndex) throws Exception;
    }

    private BenchmarkModels.ScenarioSummary executeScenario(
            String scenarioId,
            String scenarioName,
            BenchmarkConfigurationMode mode,
            String workloadDetails,
            int clientConcurrency,
            int payloadBytes,
            long originLatencyMs,
            Double baselineOriginFetches,
            TrialRunner runner) throws Exception {
        for (int w = 0; w < options.warmupTrials(); w++) {
            System.err.printf("[bench] %s (%s) warmup %d/%d%n", scenarioId, mode, w + 1, options.warmupTrials());
            runner.run(-1 - w);
        }
        List<BenchmarkModels.TrialMeasurement> trials = new ArrayList<>(options.measuredTrials());
        for (int t = 0; t < options.measuredTrials(); t++) {
            System.err.printf("[bench] %s (%s) trial %d/%d%n", scenarioId, mode, t + 1, options.measuredTrials());
            trials.add(runner.run(t + 1));
        }

        double meanFetches = avg(trials, BenchmarkModels.TrialMeasurement::originFetchAttempts);
        double stdFetches = stddev(trials, BenchmarkModels.TrialMeasurement::originFetchAttempts, meanFetches);
        Double reductionPct = null;
        if (baselineOriginFetches != null && baselineOriginFetches > 0.0) {
            reductionPct = ((baselineOriginFetches - meanFetches) / baselineOriginFetches) * 100.0;
        }

        double meanThroughput = avg(trials, BenchmarkModels.TrialMeasurement::successfulThroughputOpsPerSec);
        double stdThroughput = stddev(trials, BenchmarkModels.TrialMeasurement::successfulThroughputOpsPerSec, meanThroughput);
        double meanP99 = avg(trials, BenchmarkModels.TrialMeasurement::p99LatencyMs);
        double stdP99 = stddev(trials, BenchmarkModels.TrialMeasurement::p99LatencyMs, meanP99);
        double minP99 = trials.stream().mapToDouble(BenchmarkModels.TrialMeasurement::p99LatencyMs).min().orElse(0.0);
        double maxP99 = trials.stream().mapToDouble(BenchmarkModels.TrialMeasurement::p99LatencyMs).max().orElse(0.0);

        return new BenchmarkModels.ScenarioSummary(
                scenarioId,
                scenarioName,
                mode,
                workloadDetails,
                clientConcurrency,
                payloadBytes,
                originLatencyMs,
                trials.size(),
                meanFetches,
                stdFetches,
                reductionPct,
                avg(trials, BenchmarkModels.TrialMeasurement::coalescedRequests),
                avg(trials, BenchmarkModels.TrialMeasurement::peakOriginConcurrency),
                avg(trials, BenchmarkModels.TrialMeasurement::attemptedThroughputOpsPerSec),
                meanThroughput,
                stdThroughput,
                avg(trials, BenchmarkModels.TrialMeasurement::availabilityRate),
                avg(trials, BenchmarkModels.TrialMeasurement::errorRate),
                avg(trials, BenchmarkModels.TrialMeasurement::rejectionRate),
                avg(trials, BenchmarkModels.TrialMeasurement::staleResponses),
                avg(trials, BenchmarkModels.TrialMeasurement::failedResponses),
                avg(trials, BenchmarkModels.TrialMeasurement::rateLimitedRequests),
                avg(trials, BenchmarkModels.TrialMeasurement::concurrencyRejections),
                avg(trials, BenchmarkModels.TrialMeasurement::meanLatencyMs),
                avg(trials, BenchmarkModels.TrialMeasurement::p50LatencyMs),
                avg(trials, BenchmarkModels.TrialMeasurement::p95LatencyMs),
                meanP99,
                minP99,
                maxP99,
                stdP99,
                avg(trials, BenchmarkModels.TrialMeasurement::maxLatencyMs),
                avg(trials, BenchmarkModels.TrialMeasurement::successP99LatencyMs),
                avg(trials, BenchmarkModels.TrialMeasurement::rejectionP99LatencyMs),
                trials.getLast().perTenant(),
                List.copyOf(trials));
    }

    private BenchmarkModels.TrialMeasurement runStampedeTrial(
            int trialIndex,
            BenchmarkConfigurationMode mode,
            int clients,
            int payloadBytes,
            long originLatencyMs) throws Exception {
        byte[] payload = makePayload(payloadBytes);
        CacheConfig cacheConfig = CacheConfig.builder().sweepInterval(Duration.ZERO).build();
        CoordinatorConfig coordConfig = buildCoordinatorConfig(mode, 16, 16, Duration.ofMillis(500),
                TenantResiliencePolicy.strict(), RateLimitPolicy.unlimited(), Map.of());
        ServerConfig serverConfig = ServerConfig.builder().port(0).maxActiveConnections(1024).backlog(1024).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("portal", origin.baseUri()),
                     Duration.ofSeconds(3), Duration.ofSeconds(5), 2 * 1024 * 1024);
             CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
             TcpServer server = new TcpServer(serverConfig, coordinator)) {

            cache.addTenant("portal", 64);
            origin.setResource("portal", "hot-key", payload);
            origin.setLatency(Duration.ofMillis(originLatencyMs));
            server.start();

            ClientRecorder recorder = new ClientRecorder();
            CyclicBarrier gate = new CyclicBarrier(clients);
            long wallStart;
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<SurgeShieldClient> opened = openClients(server.port(), clients);
                wallStart = System.nanoTime();
                List<Future<?>> futures = new ArrayList<>(clients);
                for (int i = 0; i < clients; i++) {
                    SurgeShieldClient client = opened.get(i);
                    futures.add(pool.submit(() -> {
                        gate.await(5, TimeUnit.SECONDS);
                        long t0 = System.nanoTime();
                        ProtocolResponse resp = client.get("portal", "hot-key");
                        recorder.record("portal", resp.status(), System.nanoTime() - t0);
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
                long wallEnd = System.nanoTime();
                closeClients(opened);
                return toTrialMeasurement(trialIndex, wallEnd - wallStart, recorder, coordinator.metricsSnapshot(), origin.totalRequests());
            }
        }
    }

    private BenchmarkModels.TrialMeasurement runSimultaneousExpirationTrial(
            int trialIndex,
            BenchmarkConfigurationMode mode,
            int payloadBytes,
            long originLatencyMs) throws Exception {
        byte[] payload = makePayload(payloadBytes);
        Duration freshTtl = Duration.ofMillis(120);
        Duration staleRetention = mode == BenchmarkConfigurationMode.FULL_SURGESHIELD
                ? Duration.ofSeconds(3)
                : Duration.ZERO;
        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(freshTtl)
                .defaultStaleRetention(staleRetention)
                .build();
        TenantResiliencePolicy policy = mode == BenchmarkConfigurationMode.FULL_SURGESHIELD
                ? TenantResiliencePolicy.full()
                : TenantResiliencePolicy.strict();
        CoordinatorConfig coordConfig = buildCoordinatorConfig(mode, 8, 8, Duration.ofMillis(80),
                policy, RateLimitPolicy.unlimited(), Map.of());
        ServerConfig serverConfig = ServerConfig.builder().port(0).maxActiveConnections(512).backlog(1024).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("portal", origin.baseUri()),
                     Duration.ofSeconds(3), Duration.ofSeconds(5), 2 * 1024 * 1024);
             CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
             TcpServer server = new TcpServer(serverConfig, coordinator)) {

            cache.addTenant("portal", 128);
            for (int k = 0; k < options.expirationKeys(); k++) {
                String key = "popular-" + k;
                origin.setResource("portal", key, payload);
                cache.put("portal", key, payload);
            }
            origin.setLatency(Duration.ofMillis(originLatencyMs));
            server.start();

            // Wait for simultaneous expiration across all populated keys
            Thread.sleep(160);
            origin.resetCounts();

            int clients = options.expirationClients();
            int ops = options.expirationOpsPerClient();
            ClientRecorder recorder = new ClientRecorder();
            List<SurgeShieldClient> opened = openClients(server.port(), clients);
            CyclicBarrier gate = new CyclicBarrier(clients);
            long wallStart = System.nanoTime();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>(clients);
                for (int c = 0; c < clients; c++) {
                    final int clientId = c;
                    final SurgeShieldClient client = opened.get(c);
                    futures.add(pool.submit(() -> {
                        gate.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < ops; i++) {
                            String key = "popular-" + ((clientId * 7 + i) % options.expirationKeys());
                            long t0 = System.nanoTime();
                            ProtocolResponse resp = client.get("portal", key);
                            recorder.record("portal", resp.status(), System.nanoTime() - t0);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            } finally {
                closeClients(opened);
            }
            long wallEnd = System.nanoTime();
            return toTrialMeasurement(trialIndex, wallEnd - wallStart, recorder, coordinator.metricsSnapshot(), origin.totalRequests());
        }
    }

    private BenchmarkModels.TrialMeasurement runOutageTrial(
            int trialIndex,
            BenchmarkConfigurationMode mode,
            int payloadBytes,
            long originLatencyMs,
            boolean afterHardExpiration) throws Exception {
        byte[] payload = makePayload(payloadBytes);
        Duration freshTtl = Duration.ofMillis(90);
        Duration staleRetention = mode == BenchmarkConfigurationMode.FULL_SURGESHIELD
                ? Duration.ofMillis(650)
                : Duration.ZERO;
        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(freshTtl)
                .defaultStaleRetention(staleRetention)
                .build();
        TenantResiliencePolicy policy = mode == BenchmarkConfigurationMode.FULL_SURGESHIELD
                ? TenantResiliencePolicy.staleIfErrorOnly()
                : TenantResiliencePolicy.strict();
        CoordinatorConfig coordConfig = buildCoordinatorConfig(mode, 16, 16, Duration.ofMillis(100),
                policy, RateLimitPolicy.unlimited(), Map.of());
        ServerConfig serverConfig = ServerConfig.builder().port(0).maxActiveConnections(256).backlog(512).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("portal", origin.baseUri()),
                     Duration.ofSeconds(2), Duration.ofSeconds(2), 1024 * 1024);
             CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
             TcpServer server = new TcpServer(serverConfig, coordinator)) {

            cache.addTenant("portal", 64);
            int keyCount = 10;
            for (int k = 0; k < keyCount; k++) {
                String key = "item-" + k;
                origin.setResource("portal", key, payload);
                cache.put("portal", key, payload);
            }
            origin.setLatency(Duration.ofMillis(originLatencyMs));
            origin.setOutage(true, 503);
            server.start();

            if (afterHardExpiration) {
                Thread.sleep(800);
            } else {
                Thread.sleep(120);
            }
            origin.resetCounts();

            int clients = options.outageClients();
            ClientRecorder recorder = new ClientRecorder();
            List<SurgeShieldClient> opened = openClients(server.port(), clients);
            CyclicBarrier gate = new CyclicBarrier(clients);
            long phaseNanos = TimeUnit.MILLISECONDS.toNanos(options.outagePhaseMillis());
            long wallStart = System.nanoTime();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>(clients);
                for (int c = 0; c < clients; c++) {
                    final int clientId = c;
                    final SurgeShieldClient client = opened.get(c);
                    futures.add(pool.submit(() -> {
                        gate.await(5, TimeUnit.SECONDS);
                        long deadline = System.nanoTime() + phaseNanos;
                        int idx = clientId;
                        while (System.nanoTime() < deadline) {
                            String key = "item-" + (idx++ % keyCount);
                            long t0 = System.nanoTime();
                            ProtocolResponse resp = client.get("portal", key);
                            recorder.record("portal", resp.status(), System.nanoTime() - t0);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            } finally {
                closeClients(opened);
            }
            long wallEnd = System.nanoTime();
            return toTrialMeasurement(trialIndex, wallEnd - wallStart, recorder, coordinator.metricsSnapshot(), origin.totalRequests());
        }
    }

    private BenchmarkModels.TrialMeasurement runContentionTrial(
            int trialIndex,
            BenchmarkConfigurationMode mode,
            int payloadBytes,
            long originLatencyMs) throws Exception {
        byte[] payload = makePayload(payloadBytes);
        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(Duration.ofSeconds(30))
                .build();

        Map<String, RateLimitPolicy> ratePolicies = mode == BenchmarkConfigurationMode.FULL_SURGESHIELD
                ? Map.of(
                "noisy", RateLimitPolicy.of(12, 60.0),
                "normal-1", RateLimitPolicy.of(300, 1000.0),
                "normal-2", RateLimitPolicy.of(300, 1000.0),
                "normal-3", RateLimitPolicy.of(300, 1000.0))
                : Map.of();

        CoordinatorConfig coordConfig = buildCoordinatorConfig(
                mode, 12, 6, Duration.ofMillis(40),
                TenantResiliencePolicy.strict(), RateLimitPolicy.unlimited(), ratePolicies);
        ServerConfig serverConfig = ServerConfig.builder().port(0).maxActiveConnections(512).backlog(1024).build();

        Map<String, URI> origins = new LinkedHashMap<>();
        List<String> normalTenants = List.of("normal-1", "normal-2", "normal-3");
        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig)) {

            for (String t : normalTenants) {
                origins.put(t, origin.baseUri());
                cache.addTenant(t, 128);
                for (int k = 0; k < 20; k++) {
                    String key = "nkey-" + k;
                    origin.setResource(t, key, payload);
                    if (k < 18) {
                        cache.put(t, key, payload); // 90% warm steady-state traffic
                    }
                }
            }
            origins.put("noisy", origin.baseUri());
            cache.addTenant("noisy", 64);
            for (int k = 0; k < 200; k++) {
                origin.setResource("noisy", "surge-" + k, payload);
            }

            origin.setLatency(Duration.ofMillis(originLatencyMs));

            try (HttpOriginLoader loader = new HttpOriginLoader(
                    origins, Duration.ofSeconds(3), Duration.ofSeconds(5), 1024 * 1024);
                 CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
                 TcpServer server = new TcpServer(serverConfig, coordinator)) {
                server.start();

                int normalPerTenant = options.contentionNormalClientsPerTenant();
                int noisyClients = options.contentionNoisyClients();
                int totalClients = 3 * normalPerTenant + noisyClients;
                ClientRecorder recorder = new ClientRecorder();
                List<SurgeShieldClient> opened = openClients(server.port(), totalClients);
                CyclicBarrier gate = new CyclicBarrier(totalClients);

                long wallStart = System.nanoTime();
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    List<Future<?>> futures = new ArrayList<>(totalClients);
                    int socketIdx = 0;

                    for (String tenant : normalTenants) {
                        for (int c = 0; c < normalPerTenant; c++) {
                            final int cid = c;
                            final SurgeShieldClient client = opened.get(socketIdx++);
                            futures.add(pool.submit(() -> {
                                gate.await(5, TimeUnit.SECONDS);
                                for (int i = 0; i < options.contentionNormalOps(); i++) {
                                    String key = "nkey-" + ((cid + i) % 20);
                                    long t0 = System.nanoTime();
                                    ProtocolResponse resp = client.get(tenant, key);
                                    recorder.record(tenant, resp.status(), System.nanoTime() - t0);
                                }
                                return null;
                            }));
                        }
                    }

                    for (int c = 0; c < noisyClients; c++) {
                        final int cid = c;
                        final SurgeShieldClient client = opened.get(socketIdx++);
                        futures.add(pool.submit(() -> {
                            gate.await(5, TimeUnit.SECONDS);
                            for (int i = 0; i < options.contentionNoisyOps(); i++) {
                                String key = "surge-" + ((cid * 31 + i) % 200);
                                long t0 = System.nanoTime();
                                ProtocolResponse resp = client.get("noisy", key);
                                recorder.record("noisy", resp.status(), System.nanoTime() - t0);
                            }
                            return null;
                        }));
                    }

                    for (Future<?> f : futures) {
                        f.get(60, TimeUnit.SECONDS);
                    }
                } finally {
                    closeClients(opened);
                }
                long wallEnd = System.nanoTime();
                return toTrialMeasurement(trialIndex, wallEnd - wallStart, recorder, coordinator.metricsSnapshot(), origin.totalRequests());
            }
        }
    }

    private BenchmarkModels.TrialMeasurement runSteadyStateTrial(
            int trialIndex,
            BenchmarkConfigurationMode mode,
            int clients,
            int hitPct,
            int payloadBytes,
            long originLatencyMs) throws Exception {
        byte[] payload = makePayload(payloadBytes);
        int warmKeys = 200;
        int missKeys = hitPct == 100 ? 0 : 25;
        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(Duration.ofSeconds(60))
                .build();
        CoordinatorConfig coordConfig = mode == BenchmarkConfigurationMode.FULL_SURGESHIELD
                ? buildCoordinatorConfig(mode, 32, 16, Duration.ofMillis(250),
                TenantResiliencePolicy.full(), RateLimitPolicy.of(1_000_000L, 1_000_000.0), Map.of())
                : buildCoordinatorConfig(mode, 32, 16, Duration.ofMillis(250),
                TenantResiliencePolicy.strict(), RateLimitPolicy.unlimited(), Map.of());
        ServerConfig serverConfig = ServerConfig.builder().port(0).maxActiveConnections(512).backlog(1024).build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0);
             CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
             HttpOriginLoader loader = new HttpOriginLoader(
                     Map.of("steady", origin.baseUri()),
                     Duration.ofSeconds(3), Duration.ofSeconds(5), 2 * 1024 * 1024);
             CacheCoordinator coordinator = new CacheCoordinator(cache, loader, coordConfig);
             TcpServer server = new TcpServer(serverConfig, coordinator)) {

            cache.addTenant("steady", 512);
            for (int k = 0; k < warmKeys; k++) {
                String key = "warm-" + k;
                origin.setResource("steady", key, payload);
                cache.put("steady", key, payload);
            }
            for (int k = 0; k < missKeys; k++) {
                origin.setResource("steady", "miss-" + k, payload);
            }
            origin.setLatency(Duration.ofMillis(originLatencyMs));
            server.start();

            int ops = options.steadyStateOpsPerClient();
            ClientRecorder recorder = new ClientRecorder();
            List<SurgeShieldClient> opened = openClients(server.port(), clients);
            CyclicBarrier gate = new CyclicBarrier(clients);

            long wallStart = System.nanoTime();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>(clients);
                for (int c = 0; c < clients; c++) {
                    final int cid = c;
                    final SurgeShieldClient client = opened.get(c);
                    futures.add(pool.submit(() -> {
                        gate.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < ops; i++) {
                            String key;
                            if (hitPct < 100 && (i % 10) == 0) {
                                key = "miss-" + ((cid + i) % missKeys);
                            } else {
                                key = "warm-" + ((cid * 13 + i) % warmKeys);
                            }
                            long t0 = System.nanoTime();
                            ProtocolResponse resp = client.get("steady", key);
                            recorder.record("steady", resp.status(), System.nanoTime() - t0);
                        }
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(20, TimeUnit.SECONDS);
                }
            } finally {
                closeClients(opened);
            }
            long wallEnd = System.nanoTime();
            return toTrialMeasurement(trialIndex, wallEnd - wallStart, recorder, coordinator.metricsSnapshot(), origin.totalRequests());
        }
    }

    private static CoordinatorConfig buildCoordinatorConfig(
            BenchmarkConfigurationMode mode,
            int globalLimit,
            int tenantLimit,
            Duration acquireTimeout,
            TenantResiliencePolicy defaultPolicy,
            RateLimitPolicy defaultRatePolicy,
            Map<String, RateLimitPolicy> perTenantRates) {
        CoordinatorConfig.Builder builder = CoordinatorConfig.builder()
                .globalMaxConcurrentFetches(globalLimit)
                .defaultTenantMaxConcurrentFetches(tenantLimit)
                .permitAcquireTimeout(acquireTimeout)
                .defaultResiliencePolicy(defaultPolicy)
                .defaultRateLimitPolicy(defaultRatePolicy);
        for (Map.Entry<String, RateLimitPolicy> e : perTenantRates.entrySet()) {
            builder.tenantRateLimitPolicy(e.getKey(), e.getValue());
        }
        return switch (mode) {
            case CONVENTIONAL_LRU -> builder
                    .singleflightEnabled(false)
                    .downstreamConcurrencyLimitEnabled(false)
                    .build();
            case LRU_WITH_SINGLEFLIGHT -> builder
                    .singleflightEnabled(true)
                    .downstreamConcurrencyLimitEnabled(false)
                    .build();
            case SINGLEFLIGHT_BOUNDED_CONCURRENCY, FULL_SURGESHIELD -> builder
                    .singleflightEnabled(true)
                    .downstreamConcurrencyLimitEnabled(true)
                    .build();
        };
    }

    private static List<SurgeShieldClient> openClients(int port, int count) throws IOException {
        List<SurgeShieldClient> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(new SurgeShieldClient("127.0.0.1", port,
                    Duration.ofSeconds(3), Duration.ofSeconds(10), 64 * 1024, 2 * 1024 * 1024));
        }
        return list;
    }

    private static void closeClients(List<SurgeShieldClient> clients) {
        for (SurgeShieldClient c : clients) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static byte[] makePayload(int size) {
        byte[] out = new byte[size];
        byte[] pattern = "surgeshield-benchmark-payload-".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < size; i++) {
            out[i] = pattern[i % pattern.length];
        }
        return out;
    }

    private static BenchmarkModels.TrialMeasurement toTrialMeasurement(
            int trialIndex,
            long wallNanos,
            ClientRecorder recorder,
            MetricsSnapshot serverMetrics,
            long simulatedOriginRequests) {
        double wallSeconds = Math.max(1e-6, wallNanos / 1_000_000_000.0);
        LatencySnapshot all = recorder.allLatency.snapshot();
        LatencySnapshot ok = recorder.successLatency.snapshot();
        LatencySnapshot rej = recorder.rejectionLatency.snapshot();

        long total = recorder.total.get();
        long successes = recorder.successes.get();
        long stale = recorder.stale.get();
        long failures = recorder.failures.get();
        long rateLimited = recorder.rateLimited.get();
        long overloaded = recorder.overloaded.get();

        Map<String, BenchmarkModels.TenantBreakdown> perTenant = new LinkedHashMap<>();
        for (Map.Entry<String, TenantRecorder> entry : recorder.perTenant.entrySet()) {
            TenantRecorder tr = entry.getValue();
            LatencySnapshot ts = tr.latency.snapshot();
            long tTotal = tr.total.get();
            long tOk = tr.successes.get();
            perTenant.put(entry.getKey(), new BenchmarkModels.TenantBreakdown(
                    entry.getKey(),
                    tTotal,
                    tOk,
                    tr.rateLimited.get(),
                    tr.overloaded.get(),
                    tr.failures.get(),
                    tTotal / wallSeconds,
                    tOk / wallSeconds,
                    ts.meanMillis(),
                    ts.p50Millis(),
                    ts.p95Millis(),
                    ts.p99Millis(),
                    ts.maxMillis()));
        }

        return new BenchmarkModels.TrialMeasurement(
                trialIndex,
                total,
                successes,
                stale,
                failures,
                rateLimited,
                overloaded,
                serverMetrics.originFetchAttempts(),
                simulatedOriginRequests,
                serverMetrics.coalescedRequests(),
                serverMetrics.peakOriginConcurrency(),
                serverMetrics.hitRate(),
                total == 0 ? 0.0 : (double) successes / total,
                total == 0 ? 0.0 : (double) failures / total,
                total == 0 ? 0.0 : (double) (rateLimited + overloaded) / total,
                wallNanos / 1_000_000.0,
                total / wallSeconds,
                successes / wallSeconds,
                all.meanMillis(),
                all.p50Millis(),
                all.p95Millis(),
                all.p99Millis(),
                all.maxMillis(),
                ok.p99Millis(),
                rej.p99Millis(),
                Map.copyOf(perTenant));
    }

    private static double avg(
            List<BenchmarkModels.TrialMeasurement> trials,
            java.util.function.ToDoubleFunction<BenchmarkModels.TrialMeasurement> extractor) {
        return trials.stream().mapToDouble(extractor).average().orElse(0.0);
    }

    private static double stddev(
            List<BenchmarkModels.TrialMeasurement> trials,
            java.util.function.ToDoubleFunction<BenchmarkModels.TrialMeasurement> extractor,
            double mean) {
        if (trials.size() <= 1) return 0.0;
        double sumSq = 0.0;
        for (BenchmarkModels.TrialMeasurement t : trials) {
            double diff = extractor.applyAsDouble(t) - mean;
            sumSq += diff * diff;
        }
        return Math.sqrt(sumSq / (trials.size() - 1));
    }

    private static final class TenantRecorder {
        final AtomicLong total = new AtomicLong();
        final AtomicLong successes = new AtomicLong();
        final AtomicLong rateLimited = new AtomicLong();
        final AtomicLong overloaded = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final BoundedLatencyHistogram latency = new BoundedLatencyHistogram();
    }

    private static final class ClientRecorder {
        final AtomicLong total = new AtomicLong();
        final AtomicLong successes = new AtomicLong();
        final AtomicLong stale = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final AtomicLong rateLimited = new AtomicLong();
        final AtomicLong overloaded = new AtomicLong();
        final BoundedLatencyHistogram allLatency = new BoundedLatencyHistogram();
        final BoundedLatencyHistogram successLatency = new BoundedLatencyHistogram();
        final BoundedLatencyHistogram rejectionLatency = new BoundedLatencyHistogram();
        final ConcurrentHashMap<String, TenantRecorder> perTenant = new ConcurrentHashMap<>();

        void record(String tenantId, ResponseStatus status, long durationNanos) {
            total.incrementAndGet();
            allLatency.record(durationNanos);
            TenantRecorder tr = perTenant.computeIfAbsent(tenantId, ignored -> new TenantRecorder());
            tr.total.incrementAndGet();
            tr.latency.record(durationNanos);

            switch (status) {
                case OK -> {
                    successes.incrementAndGet();
                    tr.successes.incrementAndGet();
                    successLatency.record(durationNanos);
                }
                case STALE_OK -> {
                    successes.incrementAndGet();
                    stale.incrementAndGet();
                    tr.successes.incrementAndGet();
                    successLatency.record(durationNanos);
                }
                case RATE_LIMITED -> {
                    rateLimited.incrementAndGet();
                    tr.rateLimited.incrementAndGet();
                    rejectionLatency.record(durationNanos);
                }
                case OVERLOADED -> {
                    overloaded.incrementAndGet();
                    tr.overloaded.incrementAndGet();
                    rejectionLatency.record(durationNanos);
                }
                case NOT_FOUND, INVALID_COMMAND, UNKNOWN_TENANT, UPSTREAM_ERROR, INTERNAL_ERROR -> {
                    failures.incrementAndGet();
                    tr.failures.incrementAndGet();
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path outputDir = Path.of(args.length > 0 ? args[0] : "benchmarks/results");
        SurgeShieldBenchmarkRunner runner = new SurgeShieldBenchmarkRunner(Options.standard());
        BenchmarkModels.BenchmarkReport report = runner.runAll();

        Path csvPath = outputDir.resolve("benchmark-results.csv");
        Path jsonPath = outputDir.resolve("benchmark-results.json");
        BenchmarkReportWriter.writeCsv(report, csvPath);
        BenchmarkReportWriter.writeJson(report, jsonPath);

        System.out.println("Wrote CSV:  " + csvPath.toAbsolutePath());
        System.out.println("Wrote JSON: " + jsonPath.toAbsolutePath());
        for (BenchmarkModels.ScenarioSummary s : report.summaries()) {
            System.out.printf("[%s | %-34s] origin=%.1f red=%s%% coalesced=%.1f peak=%.1f succTput=%.1f/s p99=%.2fms avail=%.1f%%%n",
                    s.scenarioId(),
                    s.mode().displayName(),
                    s.meanOriginFetchAttempts(),
                    s.backendRequestReductionPct() == null ? "-" : String.format("%.2f", s.backendRequestReductionPct()),
                    s.meanCoalescedRequests(),
                    s.meanPeakOriginConcurrency(),
                    s.meanSuccessfulThroughputOpsPerSec(),
                    s.meanP99LatencyMs(),
                    s.meanAvailabilityRate() * 100.0);
        }
    }
}
