package com.rahulreigns.surgeshield;

import java.util.*;
import java.util.concurrent.*;
import java.time.Instant;

/** One workload runner for the website and CLI. Both modes use real TCP and HTTP. */
final class Experiment {
    enum Scenario { STAMPEDE, EXPIRY, OUTAGE, NOISY, WARM }
    static final int ORIGIN_DELAY_MS = 40;
    static final long TTL = TimeUnit.SECONDS.toNanos(30);
    private record Job(String tenant, String key, int repetitions) {}
    private record Sample(String tenant, CacheCoordinator.Status status, long nanos) {
        boolean success() { return status == CacheCoordinator.Status.FRESH || status == CacheCoordinator.Status.LOADED
                || status == CacheCoordinator.Status.STALE; }
    }
    record Report(int requests, int successful, int freshHits, int loaded, int stale,
                  int rejected, int failed, long fetches, long attempts, int peakOrigin,
                  long coalesced, double throughput, Double p50, Double p95, Double p99,
                  double clientMs, double drainMs, Map<String, TenantReport> tenants) {
        String json() {
            StringJoiner perTenant = new StringJoiner(",", "{", "}");
            tenants.forEach((name, t) -> perTenant.add("\"" + name + "\":" + t.json()));
            return String.format(Locale.ROOT,
                    "{\"requests\":%d,\"successful\":%d,\"freshHits\":%d,\"loaded\":%d,\"stale\":%d," +
                    "\"rejected\":%d,\"failed\":%d,\"fetches\":%d,\"attempts\":%d,\"peakOrigin\":%d," +
                    "\"coalesced\":%d,\"throughput\":%.3f,\"p50\":%s,\"p95\":%s,\"p99\":%s," +
                    "\"clientMs\":%.3f,\"drainMs\":%.3f,\"tenants\":%s}", requests, successful, freshHits,
                    loaded, stale, rejected, failed, fetches, attempts, peakOrigin, coalesced, throughput,
                    number(p50), number(p95), number(p99), clientMs, drainMs, perTenant);
        }
    }
    record TenantReport(int requests, int successful, int rejected, Double p99) {
        String json() { return String.format(Locale.ROOT, "{\"requests\":%d,\"successful\":%d,\"rejected\":%d,\"p99\":%s}",
                requests, successful, rejected, number(p99)); }
    }
    record Comparison(Scenario scenario, int clients, boolean protectedFirst, Report baseline, Report shield) {
        String json() {
            return "{\"scenario\":\"" + scenario + "\",\"clients\":" + clients + ",\"originDelayMs\":" + ORIGIN_DELAY_MS
                    + ",\"measuredAt\":\"" + Instant.now() + "\",\"protectedFirst\":" + protectedFirst
                    + ",\"baseline\":" + baseline.json() + ",\"shield\":" + shield.json() + "}";
        }
    }
    static Comparison compare(Scenario scenario, int clients, boolean protectedFirst) throws Exception {
        if (clients < 4 || clients > 64) throw new IllegalArgumentException("Clients must be 4–64");
        Report baseline, shield;
        if (protectedFirst) { shield = run(scenario, clients, true); baseline = run(scenario, clients, false); }
        else { baseline = run(scenario, clients, false); shield = run(scenario, clients, true); }
        return new Comparison(scenario, clients, protectedFirst, baseline, shield);
    }

    private static Report run(Scenario scenario, int clients, boolean protectedMode) throws Exception {
        List<Job> jobs = jobs(scenario, clients);
        boolean refresh = scenario == Scenario.EXPIRY;
        boolean staleIfError = scenario == Scenario.OUTAGE || refresh;
        var normal = new CacheCoordinator.Policy(128, 4, 1000, 1000, TTL, TTL, refresh, staleIfError);
        var busy = new CacheCoordinator.Policy(128, 4, Math.max(1, clients / 4), 1, TTL, TTL, false, false);
        Map<String, CacheCoordinator.Policy> policies = scenario == Scenario.NOISY
                ? Map.of("normal", normal, "busy", busy) : Map.of("normal", normal);
        try (var origin = new SimulatedOrigin(ORIGIN_DELAY_MS, scenario == Scenario.OUTAGE);
             var loader = new HttpOrigin(origin.port());
             var coordinator = new CacheCoordinator(policies, loader, protectedMode, 8, System::nanoTime);
             var server = new TcpServer(coordinator)) {
            loader.load("normal", "warmup"); // Same connection warmup, excluded from results.
            origin.reset();
            long now = System.nanoTime();
            if (scenario == Scenario.OUTAGE || scenario == Scenario.EXPIRY || scenario == Scenario.WARM) {
                long loadedAt = scenario == Scenario.WARM ? now : now - TTL - 1;
                for (Job job : jobs) coordinator.seed(job.tenant, job.key, "previous-value", loadedAt);
            }
            List<Sample> samples = new ArrayList<>();
            long elapsed;
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var ready = new CyclicBarrier(clients + 1);
                var start = new CountDownLatch(1);
                List<Future<List<Sample>>> tasks = new ArrayList<>();
                for (Job job : jobs) tasks.add(pool.submit(() -> {
                    List<Sample> result = new ArrayList<>();
                    try (var client = new TcpServer.Client(server.port())) {
                        if (!"PONG".equals(client.send("PING"))) throw new IllegalStateException("Connection handshake failed");
                        ready.await(5, TimeUnit.SECONDS);
                        if (!start.await(5, TimeUnit.SECONDS)) throw new TimeoutException("Start gate");
                        for (int i = 0; i < job.repetitions; i++) {
                            long begin = System.nanoTime();
                            CacheCoordinator.Status status;
                            try { status = client.get(job.tenant, job.key); }
                            catch (java.io.IOException e) { status = CacheCoordinator.Status.ERROR; }
                            result.add(new Sample(job.tenant, status, System.nanoTime() - begin));
                        }
                    }
                    return result;
                }));
                try {
                    ready.await(5, TimeUnit.SECONDS);
                    long begin = System.nanoTime(); start.countDown();
                    for (var task : tasks) samples.addAll(task.get(5, TimeUnit.SECONDS));
                    elapsed = System.nanoTime() - begin;
                } finally { start.countDown(); tasks.forEach(t -> { if (!t.isDone()) t.cancel(true); }); }
            }
            long drainStart = System.nanoTime();
            coordinator.awaitIdle(); // Include all origin calls caused by the burst, even asynchronous ones.
            double drainMs = (System.nanoTime() - drainStart) / 1e6;
            int successful = (int) samples.stream().filter(Sample::success).count();
            int rejected = rejected(samples);
            int fresh = count(samples, CacheCoordinator.Status.FRESH);
            int loaded = count(samples, CacheCoordinator.Status.LOADED);
            int stale = count(samples, CacheCoordinator.Status.STALE);
            Map<String, TenantReport> tenantReports = new TreeMap<>();
            for (String tenant : policies.keySet()) {
                List<Sample> subset = samples.stream().filter(s -> s.tenant.equals(tenant)).toList();
                tenantReports.put(tenant, new TenantReport(subset.size(), (int)subset.stream().filter(Sample::success).count(),
                        rejected(subset), percentile(subset, .99)));
            }
            return new Report(samples.size(), successful, fresh, loaded, stale, rejected,
                    samples.size() - successful - rejected, origin.requests(), coordinator.originAttempts(),
                    coordinator.peakOrigin(), coordinator.coalesced(), successful * 1e9 / Math.max(1, elapsed),
                    percentile(samples, .5), percentile(samples, .95), percentile(samples, .99), elapsed / 1e6, drainMs, tenantReports);
        }
    }

    private static List<Job> jobs(Scenario scenario, int n) {
        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < n; i++) jobs.add(switch (scenario) {
            case STAMPEDE, OUTAGE -> new Job("normal", "results", 1);
            case EXPIRY -> new Job("normal", "result-" + (i % 8), 1);
            case NOISY -> i < Math.max(1, n / 4) ? new Job("normal", "results", 1) : new Job("busy", "unique-" + i, 1);
            case WARM -> new Job("normal", "warm-" + (i % 8), 5);
        });
        return jobs;
    }
    private static int count(List<Sample> samples, CacheCoordinator.Status status) {
        return (int) samples.stream().filter(s -> s.status == status).count();
    }
    private static int rejected(List<Sample> samples) {
        return count(samples, CacheCoordinator.Status.RATE_LIMITED) + count(samples, CacheCoordinator.Status.OVERLOADED);
    }
    // Exact nearest-rank percentile for the bounded sample of successful client requests.
    private static Double percentile(List<Sample> samples, double q) {
        long[] times = samples.stream().filter(Sample::success).mapToLong(Sample::nanos).sorted().toArray();
        return times.length == 0 ? null : times[(int)Math.ceil(q * times.length) - 1] / 1e6;
    }
    static String number(Double x) { return x == null ? "null" : String.format(Locale.ROOT, "%.3f", x); }
}
