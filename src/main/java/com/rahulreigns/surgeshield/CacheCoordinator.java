package com.rahulreigns.surgeshield;

import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/** Read-through cache: short storage locks, per-key futures, and bounded origin work. */
final class CacheCoordinator implements AutoCloseable {
    enum Status { FRESH, LOADED, STALE, MISSING, RATE_LIMITED, OVERLOADED, ERROR, INVALID }
    record Response(Status status, String value) {
        static Response of(Status status) { return new Response(status, ""); }
    }
    record Policy(int capacity, int originLimit, int burst, double refillPerSecond,
                  long freshNanos, long staleNanos, boolean refresh, boolean staleIfError) {}
    private static final class Tenant {
        final TenantCache cache;
        final TokenBucket rate;
        final Semaphore permits;
        final Policy policy;
        final Map<String, CompletableFuture<Origin.Result>> flights = new HashMap<>();
        Tenant(Policy p, LongSupplier clock) {
            policy = p;
            cache = new TenantCache(p.capacity(), p.freshNanos(), p.staleNanos(), clock);
            rate = new TokenBucket(p.burst(), p.refillPerSecond(), clock);
            permits = new Semaphore(p.originLimit());
        }
    }
    private final Map<String, Tenant> tenants;
    private final Origin origin;
    private final boolean protectedMode;
    private final Semaphore global;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService sweeper = Executors.newSingleThreadScheduledExecutor();
    private final LongAdder leaders = new LongAdder(), followers = new LongAdder();
    private final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
    private final LongAdder originAttempts = new LongAdder();
    private volatile boolean closed;

    CacheCoordinator(Map<String, Policy> policies, Origin origin, boolean protectedMode,
                     int globalLimit, LongSupplier clock) {
        if (policies.isEmpty() || policies.size() > 16 || globalLimit < 1 || globalLimit > 128)
            throw new IllegalArgumentException("Invalid server limits");
        Map<String, Tenant> map = new HashMap<>();
        policies.forEach((name, p) -> {
            if (!name.matches("[A-Za-z0-9_-]{1,32}") || p.originLimit() < 1 || p.originLimit() > globalLimit)
                throw new IllegalArgumentException("Invalid tenant configuration");
            map.put(name, new Tenant(p, clock));
        });
        tenants = Map.copyOf(map); // fixed registry: no unbounded tenant creation or removal races
        this.origin = java.util.Objects.requireNonNull(origin);
        this.protectedMode = protectedMode;
        this.global = new Semaphore(globalLimit);
        sweeper.scheduleWithFixedDelay(this::sweep, 100, 100, TimeUnit.MILLISECONDS);
    }

    Response get(String tenantId, String key) {
        Tenant t = tenantId == null ? null : tenants.get(tenantId);
        if (t == null || !TenantCache.validKey(key)) return Response.of(Status.INVALID);
        if (closed) return Response.of(Status.ERROR);
        if (protectedMode && !t.rate.tryAcquire()) return Response.of(Status.RATE_LIMITED);
        TenantCache.View view = t.cache.lookup(key);
        if (view.state() == TenantCache.State.FRESH) return new Response(Status.FRESH, view.value());
        if (!protectedMode) return resolve(t, key, fetch(t, tenantId, key));

        if (view.state() == TenantCache.State.STALE && t.policy.refresh()) {
            if (t.cache.claimRefresh(key, TimeUnit.MILLISECONDS.toNanos(250))) flight(t, tenantId, key, false);
            // Recheck because a refresh may have completed or the hard deadline may have passed.
            view = t.cache.lookup(key);
            if (view.state() == TenantCache.State.FRESH) return new Response(Status.FRESH, view.value());
            if (view.state() == TenantCache.State.STALE) return new Response(Status.STALE, view.value());
        }
        try {
            // Timeout is local to this caller: never cancel the shared load.
            return resolve(t, key, flight(t, tenantId, key, true).get(2500, TimeUnit.MILLISECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); return Response.of(Status.ERROR);
        } catch (ExecutionException | TimeoutException e) {
            return resolve(t, key, Origin.Result.error(Origin.Status.TRANSIENT_ERROR));
        }
    }

    private CompletableFuture<Origin.Result> flight(Tenant t, String tenantId, String key, boolean waiting) {
        // The registry lock protects registration/cleanup only, not origin I/O or future waits.
        synchronized (t.flights) {
            var existing = t.flights.get(key);
            if (existing != null) { if (waiting) followers.increment(); return existing; }
            if (closed) return CompletableFuture.completedFuture(Origin.Result.error(Origin.Status.OVERLOADED));
            var view = t.cache.lookup(key);
            if (view.state() == TenantCache.State.FRESH)
                return CompletableFuture.completedFuture(new Origin.Result(Origin.Status.CACHED, view.value()));
            // Fail fast. Acquire the tenant permit first; never hold a global permit waiting for a tenant.
            if (!t.permits.tryAcquire()) return overloaded();
            if (!global.tryAcquire()) { t.permits.release(); return overloaded(); }
            var future = new CompletableFuture<Origin.Result>();
            t.flights.put(key, future);
            leaders.increment();
            try {
                workers.execute(() -> runFlight(t, tenantId, key, future));
            } catch (RejectedExecutionException e) {
                finish(t, key, future, Origin.Result.error(Origin.Status.OVERLOADED));
            }
            return future;
        }
    }

    private static CompletableFuture<Origin.Result> overloaded() {
        return CompletableFuture.completedFuture(Origin.Result.error(Origin.Status.OVERLOADED));
    }

    private void runFlight(Tenant t, String tenantId, String key, CompletableFuture<Origin.Result> future) {
        Origin.Result result = Origin.Result.error(Origin.Status.TRANSIENT_ERROR);
        try { result = fetch(t, tenantId, key); }
        finally { finish(t, key, future, result); }
    }

    private void finish(Tenant t, String key, CompletableFuture<Origin.Result> future, Origin.Result result) {
        synchronized (t.flights) {
            // The origin operation has ended. Release resources even after failure.
            t.flights.remove(key, future);
            global.release(); t.permits.release();
            future.complete(result);
        }
    }

    private Origin.Result fetch(Tenant t, String tenantId, String key) {
        originAttempts.increment();
        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
        try {
            Origin.Result result = origin.load(tenantId, key);
            if (result == null) return Origin.Result.error(Origin.Status.TRANSIENT_ERROR);
            switch (result.status()) {
                case OK -> t.cache.put(key, result.value());
                case MISSING, PERMANENT_ERROR -> t.cache.remove(key);
                default -> { /* Retain the previous value within its hard deadline. */ }
            }
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); return Origin.Result.error(Origin.Status.TRANSIENT_ERROR);
        } catch (Exception e) {
            return Origin.Result.error(Origin.Status.TRANSIENT_ERROR);
        } finally { active.decrementAndGet(); }
    }

    private Response resolve(Tenant t, String key, Origin.Result result) {
        return switch (result.status()) {
            case OK -> new Response(Status.LOADED, result.value());
            case CACHED -> new Response(Status.FRESH, result.value());
            case MISSING -> Response.of(Status.MISSING);
            case PERMANENT_ERROR -> Response.of(Status.ERROR);
            case OVERLOADED, TRANSIENT_ERROR -> {
                if (protectedMode && t.policy.staleIfError()) {
                    var v = t.cache.lookup(key); // Each follower independently checks hard expiration.
                    if (v.state() == TenantCache.State.FRESH) yield new Response(Status.FRESH, v.value());
                    if (v.state() == TenantCache.State.STALE) yield new Response(Status.STALE, v.value());
                }
                yield Response.of(result.status() == Origin.Status.OVERLOADED ? Status.OVERLOADED : Status.ERROR);
            }
        };
    }

    void seed(String tenantId, String key, String value, long loadedAt) {
        tenants.get(tenantId).cache.putAt(key, value, loadedAt);
    }
    void sweep() { tenants.values().forEach(t -> t.cache.sweep()); }
    long coalesced() { return followers.sum(); }
    long leaders() { return leaders.sum(); }
    long originAttempts() { return originAttempts.sum(); }
    int peakOrigin() { return peak.get(); }
    TenantCache.Stats stats(String tenantId) { return tenants.get(tenantId).cache.stats(); }

    int inFlight() {
        int n = 0;
        for (Tenant t : tenants.values()) synchronized (t.flights) { n += t.flights.size(); }
        return n;
    }

    void awaitIdle() throws InterruptedException, TimeoutException {
        long start = System.nanoTime();
        while (inFlight() > 0) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(4)) throw new TimeoutException("Origin work did not finish");
            Thread.sleep(5);
        }
    }

    @Override public void close() {
        closed = true;
        sweeper.shutdownNow();
        workers.shutdown();
        try { if (!workers.awaitTermination(3, TimeUnit.SECONDS)) workers.shutdownNow(); }
        catch (InterruptedException e) { workers.shutdownNow(); Thread.currentThread().interrupt(); }
    }
}
