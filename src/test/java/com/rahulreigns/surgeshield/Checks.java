package com.rahulreigns.surgeshield;

import java.io.*;
import java.net.Socket;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Dependency-free checks also invoked by the JUnit wrapper. No assertions can be disabled. */
public final class Checks {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final CacheCoordinator.Policy DEFAULT = policy(4, false, false);
    private static CacheCoordinator.Policy policy(int permits, boolean refresh, boolean stale) {
        return new CacheCoordinator.Policy(16, permits, 1000, 1000, SECOND, 2 * SECOND, refresh, stale);
    }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    private static void await(CountDownLatch latch) throws InterruptedException {
        check(latch.await(3, TimeUnit.SECONDS), "Latch timed out");
    }
    private static void until(java.util.function.BooleanSupplier ready) throws InterruptedException {
        long start = System.nanoTime();
        while (!ready.getAsBoolean()) {
            check(System.nanoTime() - start < 3 * SECOND, "Condition timed out"); Thread.sleep(2);
        }
    }
    private static void lruAndTtl() {
        var clock = new AtomicLong();
        var cache = new TenantCache(2, SECOND, SECOND, clock::get);
        cache.put("a", "1"); cache.put("b", "2"); cache.lookup("a"); cache.put("c", "3");
        check(cache.lookup("b").state() == TenantCache.State.MISS, "LRU eviction");
        cache.put("a", "updated"); check(cache.stats().entries() == 2, "Overwrite size");
        check(cache.lookup("a").value().equals("updated"), "Overwrite value");
        clock.set(SECOND); check(cache.lookup("a").state() == TenantCache.State.STALE, "Exact freshness boundary");
        clock.set(2 * SECOND); check(cache.lookup("a").state() == TenantCache.State.MISS, "Exact hard boundary");
        cache.sweep(); check(cache.stats().entries() == 0, "Active sweep");
        check(cache.stats().evictions() == 1 && cache.stats().expirations() == 2, "Cache counters");
        try { cache.put("bad key", "x"); throw new AssertionError("Invalid key accepted"); } catch (IllegalArgumentException expected) {}
        try { cache.put("a", "x".repeat(2049)); throw new AssertionError("Oversized value accepted"); } catch (IllegalArgumentException expected) {}
    }
    private static void concurrentCache() throws Exception {
        var cache = new TenantCache(16, 100 * SECOND, SECOND, System::nanoTime);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                int id = i;
                futures.add(pool.submit(() -> {
                    for (int k = 0; k < 500; k++) {
                        String key = "k" + ((k + id) % 30);
                        cache.put(key, key); var view = cache.lookup(key);
                        check(view.state() == TenantCache.State.MISS || key.equals(view.value()), "Wrong cache value");
                        if (k % 11 == 0) cache.remove(key);
                        check(cache.stats().entries() <= 16, "Capacity invariant");
                    }
                }));
            }
            for (var f : futures) f.get(5, TimeUnit.SECONDS);
        }
    }
    private static void activeExpiryAndTenants() throws Exception {
        var clock = new AtomicLong();
        try (var c = new CacheCoordinator(Map.of("a", DEFAULT, "b", DEFAULT), (t,k) -> Origin.Result.ok(t), true, 8, clock::get)) {
            check(c.get("a", "key").value().equals("a"), "Tenant a");
            check(c.get("b", "key").value().equals("b"), "Tenant b");
            check(c.get("a", "key").value().equals("a"), "Isolation");
            check(c.get("unknown", "key").status() == CacheCoordinator.Status.INVALID, "Unknown tenant");
            clock.set(3 * SECOND);
            until(() -> c.stats("a").entries() == 0 && c.stats("b").entries() == 0);
        }
    }
    private static void singleflight(boolean fail) throws Exception {
        var calls = new AtomicInteger(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        Origin origin = (t,k) -> {
            int call = calls.incrementAndGet(); entered.countDown(); await(release);
            return fail && call == 1 ? Origin.Result.error(Origin.Status.TRANSIENT_ERROR) : Origin.Result.ok("ok");
        };
        try (var c = new CacheCoordinator(Map.of("a", DEFAULT), origin, true, 4, System::nanoTime);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<CacheCoordinator.Response>> futures = new ArrayList<>();
            try {
                futures.add(pool.submit(() -> c.get("a", "key"))); await(entered);
                for (int i = 0; i < 23; i++) futures.add(pool.submit(() -> c.get("a", "key")));
                until(() -> c.coalesced() == 23);
                check(calls.get() == 1, "Exactly one overlapping fetch");
            } finally { release.countDown(); }
            for (var f : futures) {
                var response = f.get(3, TimeUnit.SECONDS);
                check(response.status() == (fail ? CacheCoordinator.Status.ERROR : CacheCoordinator.Status.LOADED), "Shared outcome");
            }
            c.awaitIdle(); check(c.inFlight() == 0, "Flight cleanup");
            check(c.get("a", "key").value().equals("ok"), "Subsequent get works");
            check(calls.get() == (fail ? 2 : 1), "Failure retry or fresh hit");
        }
    }
    private static void interruptedFollower() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        try (var c = new CacheCoordinator(Map.of("a", DEFAULT), (t,k) -> {
            calls.incrementAndGet(); entered.countDown(); await(release); return Origin.Result.ok("ok");
        }, true, 4, System::nanoTime); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var leader = pool.submit(() -> c.get("a", "key"));
            var outcome = new AtomicReference<CacheCoordinator.Response>();
            Thread follower = null;
            try {
                await(entered);
                follower = Thread.startVirtualThread(() -> outcome.set(c.get("a", "key")));
                until(() -> c.coalesced() == 1);
                follower.interrupt(); follower.join(2000);
                check(!follower.isAlive() && outcome.get().status() == CacheCoordinator.Status.ERROR, "Follower interruption");
                check(!leader.isDone() && calls.get() == 1, "Shared load not cancelled");
            } finally { release.countDown(); if (follower != null) follower.join(2000); }
            check(leader.get(3, TimeUnit.SECONDS).value().equals("ok"), "Leader still completed");
        }
    }
    private static void limitsAndParallelKeys() throws Exception {
        var entered = new CountDownLatch(2); var release = new CountDownLatch(1);
        Origin origin = (t,k) -> { entered.countDown(); await(release); return Origin.Result.ok(t + k); };
        var p = policy(1, false, false);
        try (var c = new CacheCoordinator(Map.of("a", p, "b", p, "c", p), origin, true, 2, System::nanoTime);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> c.get("a", "x")); var b = pool.submit(() -> c.get("b", "x"));
            try {
                await(entered);
                check(c.get("a", "y").status() == CacheCoordinator.Status.OVERLOADED, "Tenant permit");
                check(c.get("c", "x").status() == CacheCoordinator.Status.OVERLOADED, "Global permit");
                check(c.peakOrigin() == 2, "Parallel tenants; global peak");
            } finally { release.countDown(); }
            check(a.get(3, TimeUnit.SECONDS).value().equals("ax"), "a loaded");
            check(b.get(3, TimeUnit.SECONDS).value().equals("bx"), "b loaded");
            check(c.get("c", "x").value().equals("cx"), "Permits restored");
        }
        var enteredKeys = new CountDownLatch(2); var releaseKeys = new CountDownLatch(1);
        try (var c = new CacheCoordinator(Map.of("a", DEFAULT), (t,k) -> {
            enteredKeys.countDown(); await(releaseKeys); return Origin.Result.ok(k);
        }, true, 4, System::nanoTime); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var x = pool.submit(() -> c.get("a", "x")); var y = pool.submit(() -> c.get("a", "y"));
            try { await(enteredKeys); } finally { releaseKeys.countDown(); }
            check(x.get(3, TimeUnit.SECONDS).value().equals("x") && y.get(3, TimeUnit.SECONDS).value().equals("y"), "Independent keys");
        }
    }
    private static void stalePolicies() throws Exception {
        var clock = new AtomicLong(SECOND);
        var originStatus = new AtomicReference<>(Origin.Status.TRANSIENT_ERROR);
        try (var c = new CacheCoordinator(Map.of("a", policy(4, false, true), "b", DEFAULT),
                (t,k) -> Origin.Result.error(originStatus.get()), true, 8, clock::get)) {
            c.seed("a", "key", "old", 0); c.seed("b", "key", "old", 0);
            check(c.get("a", "key").status() == CacheCoordinator.Status.STALE, "Stale after transient failure");
            check(c.get("b", "key").status() == CacheCoordinator.Status.ERROR, "Strict freshness");
            originStatus.set(Origin.Status.MISSING);
            check(c.get("a", "key").status() == CacheCoordinator.Status.MISSING, "Missing data not masked");
            originStatus.set(Origin.Status.TRANSIENT_ERROR);
            check(c.get("a", "key").status() == CacheCoordinator.Status.ERROR, "Missing removes stale");
            c.seed("a", "key", "old", 0); clock.set(3 * SECOND);
            check(c.get("a", "key").status() == CacheCoordinator.Status.ERROR, "Hard-expired never returned");
        }
        clock.set(SECOND);
        var calls = new AtomicInteger(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var c = new CacheCoordinator(Map.of("a", policy(4, true, true)), (t,k) -> {
            calls.incrementAndGet(); entered.countDown(); await(release); return Origin.Result.ok("new");
        }, true, 4, clock::get)) {
            c.seed("a", "key", "old", 0);
            try {
                check(c.get("a", "key").status() == CacheCoordinator.Status.STALE, "Refresh returns immediately");
                await(entered);
                for (int i = 0; i < 20; i++) check(c.get("a", "key").value().equals("old"), "Stale while refreshing");
                check(calls.get() == 1, "One refresh");
            } finally { release.countDown(); }
            c.awaitIdle(); check(c.get("a", "key").value().equals("new"), "Refresh replaces value");
        }
        var failures = new AtomicInteger();
        try (var c = new CacheCoordinator(Map.of("a", policy(4, true, true)), (t,k) -> {
            failures.incrementAndGet(); return Origin.Result.error(Origin.Status.TRANSIENT_ERROR);
        }, true, 4, clock::get)) {
            c.seed("a", "key", "old", 0);
            c.get("a", "key"); c.awaitIdle();
            for (int i = 0; i < 10; i++) check(c.get("a", "key").value().equals("old"), "Failed refresh retains value");
            check(failures.get() == 1, "Refresh cooldown");
            clock.addAndGet(SECOND / 2); c.get("a", "key"); c.awaitIdle();
            check(failures.get() == 2, "Refresh eligible after cooldown");
        }
    }
    private static void rateLimiter() throws Exception {
        var clock = new AtomicLong(); var bucket = new TokenBucket(10, 2, clock::get);
        var admitted = new AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 100; i++) futures.add(pool.submit(() -> { if (bucket.tryAcquire()) admitted.incrementAndGet(); }));
            for (var f : futures) f.get(3, TimeUnit.SECONDS);
        }
        check(admitted.get() == 10, "Concurrent token consumption");
        clock.set(SECOND / 2); check(bucket.tryAcquire() && !bucket.tryAcquire(), "Refill boundary");
        var p = new CacheCoordinator.Policy(16, 4, 1, 1, SECOND, SECOND, false, false);
        try (var c = new CacheCoordinator(Map.of("a", p, "b", p), (t,k) -> Origin.Result.ok(t), true, 8, clock::get)) {
            check(c.get("a", "x").status() == CacheCoordinator.Status.LOADED, "Tenant admitted");
            check(c.get("a", "x").status() == CacheCoordinator.Status.RATE_LIMITED, "Tenant rejected");
            check(c.get("b", "x").status() == CacheCoordinator.Status.LOADED, "Other tenant unaffected");
        }
    }
    private static void tcp() throws Exception {
        try (var c = new CacheCoordinator(Map.of("a", DEFAULT), (t,k) -> Origin.Result.ok("hello\nworld"), true, 4, System::nanoTime);
             var server = new TcpServer(c); var client = new TcpServer.Client(server.port())) {
            check(client.send("PING").equals("PONG"), "PING");
            check(client.send("GET a key").equals("LOADED\thello\nworld"), "Framed payload");
            check(client.send("GET a key").equals("FRESH\thello\nworld"), "Persistent connection");
            check(client.send("BOGUS").startsWith("INVALID"), "Invalid command");
            try (var bad = new Socket("127.0.0.1", server.port())) {
                bad.setSoTimeout(2000); var out = new DataOutputStream(bad.getOutputStream());
                out.writeInt(Integer.MAX_VALUE); out.flush(); check(bad.getInputStream().read() == -1, "Oversized frame closed");
            }
        }
    }
    private static void realExperiment() throws Exception {
        var stampede = Experiment.compare(Experiment.Scenario.STAMPEDE, 12, false);
        check(stampede.shield().fetches() == 1 && stampede.shield().successful() == 12, "Real TCP + HTTP stampede");
        check(stampede.baseline().fetches() >= 1, "Origin telemetry");
        var outage = Experiment.compare(Experiment.Scenario.OUTAGE, 12, true);
        check(outage.shield().stale() == 12 && outage.baseline().successful() == 0, "Real HTTP 503 stale fallback");
        check(outage.baseline().p99() == null, "No successful latency when all fail");
        var expiry = Experiment.compare(Experiment.Scenario.EXPIRY, 12, false);
        check(expiry.shield().successful() == 12 && expiry.shield().peakOrigin() <= 4, "Background refresh bounded");
        check(expiry.shield().fetches() == expiry.shield().attempts(), "Origin work counted after drain");
    }
    @FunctionalInterface private interface Test { void run() throws Exception; }
    public static void main(String[] args) throws Exception {
        run("LRU, TTL boundaries, size limits", Checks::lruAndTtl);
        run("Concurrent cache operations", Checks::concurrentCache);
        run("Active sweeper and tenant isolation", Checks::activeExpiryAndTenants);
        run("Singleflight success", () -> singleflight(false));
        run("Singleflight failure, cleanup and retry", () -> singleflight(true));
        run("Interrupted follower does not cancel shared work", Checks::interruptedFollower);
        run("Global/tenant permits and parallel keys", Checks::limitsAndParallelKeys);
        run("Stale policies, refresh and cooldown", Checks::stalePolicies);
        run("Concurrent token bucket and tenant rate limits", Checks::rateLimiter);
        run("TCP framing and connection reuse", Checks::tcp);
        run("Real TCP/HTTP stampede, outage and expiry", Checks::realExperiment);
        System.out.println("11/11 check groups passed");
    }
    private static void run(String name, Test test) throws Exception { test.run(); System.out.println("PASS: " + name); }
}
