package com.rahulreigns.surgeshield.demo;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.TimeSource;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.config.ServerConfig;
import com.rahulreigns.surgeshield.coordination.CacheCoordinator;
import com.rahulreigns.surgeshield.metrics.BoundedLatencyHistogram;
import com.rahulreigns.surgeshield.metrics.LatencySnapshot;
import com.rahulreigns.surgeshield.metrics.MetricsSnapshot;
import com.rahulreigns.surgeshield.metrics.TenantMetricsSnapshot;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Executes controlled, bounded TCP + HTTP comparison simulations between a Conventional LRU
 * baseline and Full SurgeShield on ephemeral loopback sockets (`127.0.0.1:0`).
 */
public final class SimulationRunner {
    private static final byte[] SYNTHETIC_PAYLOAD =
            "{\"portal\":\"surgeshield-demo\",\"status\":\"published\",\"grade\":\"A\",\"credits\":4}"
                    .getBytes(StandardCharsets.UTF_8);

    /**
     * Real-time monotonic clock that supports instantaneous offset advancement when preparing
     * simultaneously expired or stale-but-retained seed data for demos.
     */
    private static final class OffsetMonotonicClock implements TimeSource {
        private final AtomicLong offsetNanos = new AtomicLong();

        @Override
        public long nanoTime() {
            return System.nanoTime() + offsetNanos.get();
        }

        void advanceMillis(long millis) {
            if (millis > 0) {
                offsetNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            }
        }
    }

    public SimulationResult run(SimulationRequest request) throws Exception {
        long suiteStart = System.nanoTime();
        SimulationResult.EngineRunReport conventional = runSingleMode(request, false);
        SimulationResult.EngineRunReport surgeShield = runSingleMode(request, true);

        Double reductionPct = null;
        if (conventional.downstreamFetches() > 0) {
            reductionPct = ((double) (conventional.downstreamFetches() - surgeShield.downstreamFetches())
                    / conventional.downstreamFetches()) * 100.0;
        }
        long totalDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - suiteStart);
        return new SimulationResult(
                UUID.randomUUID().toString(),
                Instant.now().toString(),
                request,
                conventional,
                surgeShield,
                reductionPct,
                totalDurationMs);
    }

    private SimulationResult.EngineRunReport runSingleMode(
            SimulationRequest req,
            boolean surgeShieldEnabled) throws Exception {
        OffsetMonotonicClock clock = new OffsetMonotonicClock();
        Duration freshTtl = Duration.ofMillis(req.cacheTtlMs());
        Duration staleRetention = surgeShieldEnabled ? computeStaleRetention(req) : Duration.ZERO;

        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(freshTtl)
                .defaultStaleRetention(staleRetention)
                .build();

        CoordinatorConfig coordConfig = buildCoordinatorConfig(req, surgeShieldEnabled);
        ServerConfig serverConfig = ServerConfig.builder()
                .host("127.0.0.1")
                .port(0)
                .maxActiveConnections(512)
                .backlog(512)
                .readTimeout(Duration.ofSeconds(8))
                .shutdownGracePeriod(Duration.ofMillis(500))
                .build();

        try (SimulatedOriginServer origin = new SimulatedOriginServer(0)) {
            origin.setLatency(Duration.ofMillis(req.originLatencyMs()));
            origin.setFailureProbability(req.failureProbabilityPct() / 100.0);

            Map<String, URI> tenantOrigins = configureTenants(req, origin.baseUri());
            try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig, clock);
                 HttpOriginLoader originLoader = new HttpOriginLoader(
                         tenantOrigins, Duration.ofSeconds(3), Duration.ofSeconds(5), 1024 * 1024);
                 CacheCoordinator coordinator = new CacheCoordinator(cache, originLoader, coordConfig);
                 TcpServer tcpServer = new TcpServer(serverConfig, coordinator)) {

                seedScenarioData(req, surgeShieldEnabled, origin, cache, clock);
                tcpServer.start();

                ScheduledExecutorService outageScheduler = null;
                if (req.failureDurationMs() > 0) {
                    origin.setOutage(true, 503);
                    outageScheduler = Executors.newSingleThreadScheduledExecutor(
                            Thread.ofPlatform().name("demo-outage-recover", 0).daemon(true).factory());
                    outageScheduler.schedule(() -> origin.setOutage(false),
                            req.failureDurationMs(), TimeUnit.MILLISECONDS);
                }

                try {
                    ClientStats stats = executeClientWorkload(req, tcpServer.port());
                    return buildReport(
                            surgeShieldEnabled ? "Full SurgeShield" : "Conventional LRU",
                            stats,
                            coordinator.metricsSnapshot());
                } finally {
                    if (outageScheduler != null) {
                        outageScheduler.shutdownNow();
                    }
                }
            }
        }
    }

    private static Duration computeStaleRetention(SimulationRequest req) {
        return switch (req.scenario()) {
            case SIMULTANEOUS_EXPIRATION, SLOW_DOWNSTREAM, DOWNSTREAM_OUTAGE ->
                    Duration.ofMillis(Math.max(4_000L, req.cacheTtlMs() * 3L));
            case TRAFFIC_SURGE, HOT_KEY_STAMPEDE, MULTI_TENANT_CONTENTION -> Duration.ofSeconds(10);
        };
    }

    private static CoordinatorConfig buildCoordinatorConfig(SimulationRequest req, boolean surgeShieldEnabled) {
        if (!surgeShieldEnabled) {
            return CoordinatorConfig.builder()
                    .singleflightEnabled(false)
                    .downstreamConcurrencyLimitEnabled(false)
                    .defaultResiliencePolicy(TenantResiliencePolicy.strict())
                    .defaultRateLimitPolicy(RateLimitPolicy.unlimited())
                    .originFetchTimeout(Duration.ofSeconds(6))
                    .followerWaitTimeout(Duration.ofSeconds(6))
                    .build();
        }

        CoordinatorConfig.Builder builder = CoordinatorConfig.builder()
                .singleflightEnabled(true)
                .downstreamConcurrencyLimitEnabled(true)
                .originFetchTimeout(Duration.ofSeconds(6))
                .followerWaitTimeout(Duration.ofSeconds(6));

        switch (req.scenario()) {
            case HOT_KEY_STAMPEDE -> builder
                    .globalMaxConcurrentFetches(8)
                    .defaultTenantMaxConcurrentFetches(8)
                    .permitAcquireTimeout(Duration.ofMillis(500))
                    .defaultResiliencePolicy(TenantResiliencePolicy.full())
                    .defaultRateLimitPolicy(RateLimitPolicy.unlimited());
            case TRAFFIC_SURGE -> {
                long bucketCap = Math.max(12, Math.min(40, req.requestVolume() / 15));
                double refillPerSec = Math.max(30.0, req.requestVolume() / 5.0);
                builder
                        .globalMaxConcurrentFetches(8)
                        .defaultTenantMaxConcurrentFetches(8)
                        .permitAcquireTimeout(Duration.ofMillis(Math.max(80, req.originLatencyMs() * 2L)))
                        .defaultResiliencePolicy(TenantResiliencePolicy.full())
                        .defaultRateLimitPolicy(RateLimitPolicy.of(bucketCap, refillPerSec));
            }
            case SIMULTANEOUS_EXPIRATION, SLOW_DOWNSTREAM -> builder
                    .globalMaxConcurrentFetches(8)
                    .defaultTenantMaxConcurrentFetches(8)
                    .permitAcquireTimeout(Duration.ofMillis(200))
                    .defaultResiliencePolicy(TenantResiliencePolicy.full())
                    .defaultRateLimitPolicy(RateLimitPolicy.unlimited());
            case DOWNSTREAM_OUTAGE -> builder
                    .globalMaxConcurrentFetches(8)
                    .defaultTenantMaxConcurrentFetches(8)
                    .permitAcquireTimeout(Duration.ofMillis(150))
                    .refreshFailureCooldown(Duration.ofMillis(250))
                    .refreshMaxBackoff(Duration.ofSeconds(2))
                    .defaultResiliencePolicy(TenantResiliencePolicy.full())
                    .defaultRateLimitPolicy(RateLimitPolicy.unlimited());
            case MULTI_TENANT_CONTENTION -> {
                long noisyBucket = Math.max(8, Math.min(18, req.requestVolume() / 50));
                builder
                        .globalMaxConcurrentFetches(12)
                        .defaultTenantMaxConcurrentFetches(6)
                        .permitAcquireTimeout(Duration.ofMillis(100))
                        .defaultResiliencePolicy(TenantResiliencePolicy.full())
                        .tenantRateLimitPolicy("normal-1", RateLimitPolicy.of(500, 2000.0))
                        .tenantRateLimitPolicy("normal-2", RateLimitPolicy.of(500, 2000.0))
                        .tenantRateLimitPolicy("normal-3", RateLimitPolicy.of(500, 2000.0))
                        .tenantRateLimitPolicy("noisy", RateLimitPolicy.of(noisyBucket, 40.0));
            }
        }
        return builder.build();
    }

    private static Map<String, URI> configureTenants(SimulationRequest req, URI originUri) {
        Map<String, URI> origins = new LinkedHashMap<>();
        if (req.scenario() == SimulationScenario.MULTI_TENANT_CONTENTION) {
            origins.put("normal-1", originUri);
            origins.put("normal-2", originUri);
            origins.put("normal-3", originUri);
            origins.put("noisy", originUri);
        } else {
            origins.put("portal", originUri);
        }
        return origins;
    }

    private static void seedScenarioData(
            SimulationRequest req,
            boolean surgeShieldEnabled,
            SimulatedOriginServer origin,
            CacheEngine<String, byte[]> cache,
            OffsetMonotonicClock clock) {
        if (req.scenario() == SimulationScenario.MULTI_TENANT_CONTENTION) {
            for (String normal : List.of("normal-1", "normal-2", "normal-3")) {
                cache.addTenant(normal, 128);
                for (int k = 0; k < 20; k++) {
                    String key = "nkey-" + k;
                    origin.setResource(normal, key, SYNTHETIC_PAYLOAD);
                    if (k < 17) {
                        cache.put(normal, key, SYNTHETIC_PAYLOAD);
                    }
                }
            }
            cache.addTenant("noisy", 64);
            for (int k = 0; k < 150; k++) {
                origin.setResource("noisy", "surge-" + k, SYNTHETIC_PAYLOAD);
            }
            return;
        }

        cache.addTenant("portal", 256);
        switch (req.scenario()) {
            case HOT_KEY_STAMPEDE -> origin.setResource("portal", "results-2026", SYNTHETIC_PAYLOAD);
            case TRAFFIC_SURGE -> {
                for (int k = 0; k < 40; k++) {
                    String key = "item-" + k;
                    origin.setResource("portal", key, SYNTHETIC_PAYLOAD);
                    if (k < 16) {
                        cache.put("portal", key, SYNTHETIC_PAYLOAD);
                    }
                }
            }
            case SIMULTANEOUS_EXPIRATION -> {
                int keyCount = 20;
                for (int k = 0; k < keyCount; k++) {
                    String key = "popular-" + k;
                    origin.setResource("portal", key, SYNTHETIC_PAYLOAD);
                    cache.put("portal", key, SYNTHETIC_PAYLOAD);
                }
                clock.advanceMillis(req.cacheTtlMs() + 20L);
            }
            case SLOW_DOWNSTREAM -> {
                for (int k = 0; k < 16; k++) {
                    String key = "slow-" + k;
                    origin.setResource("portal", key, SYNTHETIC_PAYLOAD);
                    cache.put("portal", key, SYNTHETIC_PAYLOAD);
                }
                for (int k = 0; k < 4; k++) {
                    origin.setResource("portal", "cold-" + k, SYNTHETIC_PAYLOAD);
                }
                // Advance seed entries past freshTtl so Conventional LRU hits slow origin while
                // SurgeShield's stale-while-revalidate shields client latency within stale retention.
                clock.advanceMillis(req.cacheTtlMs() + 20L);
            }
            case DOWNSTREAM_OUTAGE -> {
                for (int k = 0; k < 12; k++) {
                    String key = "outage-" + k;
                    origin.setResource("portal", key, SYNTHETIC_PAYLOAD);
                    cache.put("portal", key, SYNTHETIC_PAYLOAD);
                }
                clock.advanceMillis(req.cacheTtlMs() + 20L);
            }
            case MULTI_TENANT_CONTENTION -> {
                // Handled above.
            }
        }
        // Reset origin counts strictly after seeding so only live client-driven traffic is measured.
        origin.resetCounts();
    }

    private static ClientStats executeClientWorkload(SimulationRequest req, int tcpPort) throws Exception {
        int clients = req.concurrentClients();
        int totalOps = req.requestVolume();
        ClientStats stats = new ClientStats();
        List<SurgeShieldClient> opened = openClients(tcpPort, clients);

        CyclicBarrier gate = new CyclicBarrier(clients);
        long wallStart = System.nanoTime();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(clients);
            for (int c = 0; c < clients; c++) {
                final int clientId = c;
                final SurgeShieldClient client = opened.get(c);
                final int opsForClient = (totalOps / clients) + (c < (totalOps % clients) ? 1 : 0);
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    for (int i = 0; i < opsForClient; i++) {
                        if (Thread.currentThread().isInterrupted()) {
                            return null;
                        }
                        String tenantId = chooseTenant(req, clientId, clients, i);
                        String key = chooseKey(req, tenantId, clientId, i);
                        long t0 = System.nanoTime();
                        ProtocolResponse response = client.get(tenantId, key);
                        stats.record(tenantId, response.status(), System.nanoTime() - t0);
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            closeClients(opened);
        }
        stats.wallNanos = Math.max(1L, System.nanoTime() - wallStart);
        return stats;
    }

    private static String chooseTenant(SimulationRequest req, int clientId, int totalClients, int opIndex) {
        if (req.scenario() != SimulationScenario.MULTI_TENANT_CONTENTION) {
            return "portal";
        }
        if (totalClients == 1) {
            return (opIndex % 4 == 0) ? "normal-1" : "noisy";
        }
        int normalBudget = totalClients <= 3
                ? 1
                : Math.min(totalClients - 1, Math.max(3, Math.round(totalClients * 0.25f)));
        if (clientId < normalBudget) {
            return "normal-" + ((clientId % 3) + 1);
        }
        return "noisy";
    }

    private static String chooseKey(SimulationRequest req, String tenantId, int clientId, int opIndex) {
        return switch (req.scenario()) {
            case HOT_KEY_STAMPEDE -> "results-2026";
            case TRAFFIC_SURGE -> "item-" + ((clientId * 11 + opIndex) % 40);
            case SIMULTANEOUS_EXPIRATION -> "popular-" + ((clientId * 7 + opIndex) % 20);
            case SLOW_DOWNSTREAM -> (opIndex % 5 == 0)
                    ? "cold-" + ((clientId + opIndex) % 4)
                    : "slow-" + ((clientId * 5 + opIndex) % 16);
            case DOWNSTREAM_OUTAGE -> "outage-" + ((clientId + opIndex) % 12);
            case MULTI_TENANT_CONTENTION -> tenantId.equals("noisy")
                    ? "surge-" + ((clientId * 31 + opIndex) % 150)
                    : "nkey-" + ((clientId + opIndex) % 20);
        };
    }

    private static SimulationResult.EngineRunReport buildReport(
            String mode,
            ClientStats clientStats,
            MetricsSnapshot serverMetrics) {
        double wallSeconds = Math.max(1e-6, clientStats.wallNanos / 1_000_000_000.0);
        LatencySnapshot clientLat = clientStats.overallLatency.snapshot();

        long incoming = clientStats.total.get();
        long successfulResponses = clientStats.freshOk.get() + clientStats.staleOk.get();
        long rejectedResponses = clientStats.rateLimited.get() + clientStats.overloaded.get();
        double availabilityPct = incoming == 0 ? 0.0 : (successfulResponses * 100.0) / incoming;

        Map<String, SimulationResult.TenantSimulationMetrics> perTenant = new LinkedHashMap<>();
        for (Map.Entry<String, TenantRecorder> entry : clientStats.perTenant.entrySet()) {
            String tid = entry.getKey();
            TenantRecorder cr = entry.getValue();
            TenantMetricsSnapshot sm = serverMetrics.perTenant().get(tid);
            LatencySnapshot tLat = cr.latency.snapshot();

            long tIncoming = cr.total.get();
            long tFresh = cr.fresh.get();
            long tStale = cr.stale.get();
            long tRateLimited = cr.rateLimited.get();
            long tOverloaded = cr.overloaded.get();
            long tRejected = tRateLimited + tOverloaded;
            long tOriginFetches = sm != null ? sm.originFetchAttempts() : 0L;

            perTenant.put(tid, new SimulationResult.TenantSimulationMetrics(
                    tid,
                    tIncoming,
                    tFresh + tStale,
                    tFresh,
                    tStale,
                    cr.failures.get(),
                    tRejected,
                    tRateLimited,
                    tOverloaded,
                    tOriginFetches,
                    (tFresh + tStale) / wallSeconds,
                    tLat.p50Millis(),
                    tLat.p95Millis(),
                    tLat.p99Millis()));
        }

        return new SimulationResult.EngineRunReport(
                mode,
                incoming,
                serverMetrics.originFetchAttempts(),
                serverMetrics.successfulOriginFetches(),
                serverMetrics.failedOriginFetches(),
                successfulResponses / wallSeconds,
                incoming / wallSeconds,
                clientLat.meanMillis(),
                clientLat.p50Millis(),
                clientLat.p95Millis(),
                clientLat.p99Millis(),
                clientLat.maxMillis(),
                serverMetrics.hitRate() * 100.0,
                availabilityPct,
                serverMetrics.freshHits(),
                clientStats.freshOk.get(),
                clientStats.staleOk.get(),
                clientStats.failures.get(),
                rejectedResponses,
                clientStats.rateLimited.get(),
                clientStats.overloaded.get(),
                serverMetrics.coalescedRequests(),
                serverMetrics.peakOriginConcurrency(),
                serverMetrics.currentCacheSize(),
                TimeUnit.NANOSECONDS.toMillis(clientStats.wallNanos),
                Map.copyOf(perTenant));
    }

    private static List<SurgeShieldClient> openClients(int port, int count) throws IOException {
        List<SurgeShieldClient> list = new ArrayList<>(count);
        try {
            for (int i = 0; i < count; i++) {
                list.add(new SurgeShieldClient(
                        "127.0.0.1", port, Duration.ofSeconds(3), Duration.ofSeconds(8), 64 * 1024, 1024 * 1024));
            }
            return list;
        } catch (IOException e) {
            closeClients(list);
            throw e;
        }
    }

    private static void closeClients(List<SurgeShieldClient> clients) {
        for (SurgeShieldClient c : clients) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class TenantRecorder {
        final AtomicLong total = new AtomicLong();
        final AtomicLong fresh = new AtomicLong();
        final AtomicLong stale = new AtomicLong();
        final AtomicLong rateLimited = new AtomicLong();
        final AtomicLong overloaded = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final BoundedLatencyHistogram latency = new BoundedLatencyHistogram();
    }

    private static final class ClientStats {
        final AtomicLong total = new AtomicLong();
        final AtomicLong freshOk = new AtomicLong();
        final AtomicLong staleOk = new AtomicLong();
        final AtomicLong rateLimited = new AtomicLong();
        final AtomicLong overloaded = new AtomicLong();
        final AtomicLong failures = new AtomicLong();
        final BoundedLatencyHistogram overallLatency = new BoundedLatencyHistogram();
        final ConcurrentHashMap<String, TenantRecorder> perTenant = new ConcurrentHashMap<>();
        volatile long wallNanos;

        void record(String tenantId, ResponseStatus status, long durationNanos) {
            total.incrementAndGet();
            overallLatency.record(durationNanos);
            TenantRecorder tr = perTenant.computeIfAbsent(tenantId, ignored -> new TenantRecorder());
            tr.total.incrementAndGet();
            tr.latency.record(durationNanos);

            switch (status) {
                case OK -> {
                    freshOk.incrementAndGet();
                    tr.fresh.incrementAndGet();
                }
                case STALE_OK -> {
                    staleOk.incrementAndGet();
                    tr.stale.incrementAndGet();
                }
                case RATE_LIMITED -> {
                    rateLimited.incrementAndGet();
                    tr.rateLimited.incrementAndGet();
                }
                case OVERLOADED -> {
                    overloaded.incrementAndGet();
                    tr.overloaded.incrementAndGet();
                }
                case NOT_FOUND, INVALID_COMMAND, UNKNOWN_TENANT, UPSTREAM_ERROR, INTERNAL_ERROR -> {
                    failures.incrementAndGet();
                    tr.failures.incrementAndGet();
                }
            }
        }
    }
}
