package com.rahulreigns.surgeshield.coordination;

import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.ResourceLimitException;
import com.rahulreigns.surgeshield.UnknownTenantException;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.origin.OriginLoader;
import com.rahulreigns.surgeshield.origin.OriginResult;
import com.rahulreigns.surgeshield.resilience.DownstreamConcurrencyLimiter;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Coordinates cache lookups, per-key singleflight request coalescing, and bounded
 * downstream concurrency across tenants.
 *
 * <p>Blocking origin I/O and future waits never hold cache storage locks or execute inside
 * {@link ConcurrentHashMap} atomic callbacks.
 */
public final class CacheCoordinator implements AutoCloseable {
    private static final long CANCEL_DRAIN_MILLIS = 50L;

    private final CacheEngine<String, byte[]> cacheEngine;
    private final OriginLoader originLoader;
    private final CoordinatorConfig config;
    private final DownstreamConcurrencyLimiter concurrencyLimiter;
    private final ConcurrentHashMap<CacheKey, CompletableFuture<GetOutcome>> inFlight = new ConcurrentHashMap<>();
    private final AtomicInteger inFlightCount = new AtomicInteger();
    private final ExecutorService originExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public CacheCoordinator(CacheEngine<String, byte[]> cacheEngine, OriginLoader originLoader) {
        this(cacheEngine, originLoader, CoordinatorConfig.defaults());
    }

    public CacheCoordinator(
            CacheEngine<String, byte[]> cacheEngine,
            OriginLoader originLoader,
            CoordinatorConfig config) {
        this.cacheEngine = Objects.requireNonNull(cacheEngine, "cacheEngine can't be null");
        this.originLoader = Objects.requireNonNull(originLoader, "originLoader can't be null");
        this.config = Objects.requireNonNull(config, "config can't be null");
        this.concurrencyLimiter = new DownstreamConcurrencyLimiter(config);
    }

    public GetOutcome get(String tenantId, String key) {
        if (tenantId == null || tenantId.isBlank()) {
            return GetOutcome.invalidRequest("tenantId can't be blank");
        }
        if (key == null || key.isBlank()) {
            return GetOutcome.invalidRequest("key can't be blank");
        }

        // Step 1: Fast fresh cache lookup before registering any singleflight state.
        GetOutcome fastHit = tryReadCache(tenantId, key);
        if (fastHit != null) {
            return fastHit;
        }

        // Steps 2-4: Register or join an in-flight operation without blocking inside the map.
        CacheKey cacheKey = new CacheKey(tenantId, key);
        CompletableFuture<GetOutcome> existing = inFlight.get(cacheKey);
        if (existing == null) {
            if (inFlightCount.incrementAndGet() > config.maxInFlightOperations()) {
                inFlightCount.decrementAndGet();
                return GetOutcome.overloaded("Too many concurrent in-flight operations");
            }
            CompletableFuture<GetOutcome> candidate = new CompletableFuture<>();
            existing = inFlight.putIfAbsent(cacheKey, candidate);
            if (existing == null) {
                return executeLeader(cacheKey, candidate);
            }
            inFlightCount.decrementAndGet();
        }
        return awaitFollower(existing);
    }

    private GetOutcome executeLeader(CacheKey cacheKey, CompletableFuture<GetOutcome> future) {
        GetOutcome outcome = null;
        long loadToken = -1L;
        boolean hasLoadToken = false;
        try {
            // Step 5: Recheck cache to avoid redundant origin fetches caused by registration races.
            GetOutcome recheck = tryReadCache(cacheKey.tenantId(), cacheKey.key());
            if (recheck != null) {
                outcome = recheck;
                return outcome;
            }

            try {
                loadToken = cacheEngine.beginLoad(cacheKey.tenantId(), cacheKey.key());
                hasLoadToken = true;
            } catch (UnknownTenantException e) {
                outcome = GetOutcome.unknownTenant(cacheKey.tenantId());
                return outcome;
            } catch (ResourceLimitException | IllegalArgumentException e) {
                outcome = GetOutcome.invalidRequest(e.getMessage());
                return outcome;
            } catch (IllegalStateException e) {
                outcome = GetOutcome.internalError(e.getMessage());
                return outcome;
            }

            // Step 6: Acquire per-tenant and global downstream concurrency permits.
            Optional<DownstreamConcurrencyLimiter.Permit> maybePermit =
                    concurrencyLimiter.tryAcquire(cacheKey.tenantId());
            if (maybePermit.isEmpty()) {
                outcome = GetOutcome.overloaded("Downstream concurrency limit reached");
                return outcome;
            }

            // Step 7: Fetch from origin outside cache locks with bounded timeout.
            OriginResult originResult = loadFromOriginBounded(
                    cacheKey.tenantId(), cacheKey.key(), maybePermit.get());
            if (originResult == null) {
                outcome = GetOutcome.upstreamFailure("Origin loader returned null");
                return outcome;
            }

            outcome = switch (originResult.status()) {
                case SUCCESS -> storeAndReturn(cacheKey.tenantId(), cacheKey.key(), originResult.value(), loadToken);
                case NOT_FOUND -> GetOutcome.notFound();
                case TRANSIENT_FAILURE, NON_RETRYABLE_FAILURE ->
                        GetOutcome.upstreamFailure(originResult.errorMessage());
            };
            return outcome;
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            outcome = GetOutcome.internalError("Internal coordination failure: " + t.getMessage());
            return outcome;
        } finally {
            if (hasLoadToken) {
                cacheEngine.cancelLoad(cacheKey.tenantId(), cacheKey.key(), loadToken);
            }
            // Step 11 & 9: Remove conditionally before completing so retrying followers start fresh.
            if (inFlight.remove(cacheKey, future)) {
                inFlightCount.decrementAndGet();
            }
            future.complete(outcome != null
                    ? outcome
                    : GetOutcome.internalError("Leader completed without outcome"));
        }
    }

    private OriginResult loadFromOriginBounded(
            String tenantId,
            String key,
            DownstreamConcurrencyLimiter.Permit permit) {
        CountDownLatch finished = new CountDownLatch(1);
        Future<OriginResult> task;
        try {
            task = originExecutor.submit(() -> {
                try (permit) {
                    return originLoader.load(tenantId, key);
                } finally {
                    finished.countDown();
                }
            });
        } catch (RejectedExecutionException e) {
            permit.close();
            return OriginResult.transientFailure(0, "Coordinator shutting down");
        }

        try {
            return task.get(config.originFetchTimeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            try {
                // Wait briefly for interrupted origin work to unwind and release its permit.
                finished.await(CANCEL_DRAIN_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return OriginResult.transientFailure(
                    0, "Origin fetch timed out after " + config.originFetchTimeout());
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return OriginResult.transientFailure(0, "Origin fetch interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            return OriginResult.transientFailure(
                    0, "Origin loader failed: " + (cause != null ? cause.getMessage() : e.getMessage()));
        }
    }

    private GetOutcome awaitFollower(CompletableFuture<GetOutcome> future) {
        try {
            GetOutcome result = future.get(
                    config.followerWaitTimeout().toNanos(), TimeUnit.NANOSECONDS);
            return result != null
                    ? result
                    : GetOutcome.internalError("Shared singleflight future completed with null");
        } catch (TimeoutException e) {
            // Follower timing out must not cancel a shared operation needed by other clients.
            return GetOutcome.upstreamFailure("Timed out waiting for shared origin fetch");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return GetOutcome.upstreamFailure("Interrupted waiting for shared origin fetch");
        } catch (ExecutionException e) {
            return GetOutcome.internalError("Shared singleflight execution failed: " + e.getCause());
        }
    }

    private GetOutcome tryReadCache(String tenantId, String key) {
        try {
            byte[] cached = cacheEngine.get(tenantId, key);
            return cached != null ? GetOutcome.hit(cached) : null;
        } catch (UnknownTenantException e) {
            return GetOutcome.unknownTenant(tenantId);
        } catch (ResourceLimitException | IllegalArgumentException e) {
            return GetOutcome.invalidRequest(e.getMessage());
        } catch (IllegalStateException e) {
            return GetOutcome.internalError(e.getMessage());
        }
    }

    private GetOutcome storeAndReturn(String tenantId, String key, byte[] value, long loadToken) {
        if (value.length <= cacheEngine.config().maxValueBytes()) {
            try {
                boolean stored = cacheEngine.putIfLoadTokenValid(tenantId, key, value, loadToken);
                if (!stored) {
                    byte[] authoritative = cacheEngine.get(tenantId, key);
                    if (authoritative != null) {
                        return GetOutcome.hit(authoritative);
                    }
                    return GetOutcome.loaded(value);
                }
            } catch (UnknownTenantException e) {
                return GetOutcome.unknownTenant(tenantId);
            } catch (ResourceLimitException ignored) {
                // Ineligible oversized values are still returned to the caller without caching.
            } catch (IllegalStateException e) {
                return GetOutcome.internalError(e.getMessage());
            }
        }
        return GetOutcome.loaded(value);
    }

    public int registeredTenantCount() {
        return cacheEngine.tenantCount();
    }

    public int inFlightCount() {
        return inFlight.size();
    }

    int inFlightDependents(String tenantId, String key) {
        CompletableFuture<GetOutcome> future = inFlight.get(new CacheKey(tenantId, key));
        return future == null ? 0 : future.getNumberOfDependents();
    }

    public DownstreamConcurrencyLimiter concurrencyLimiter() {
        return concurrencyLimiter;
    }

    @Override
    public void close() {
        originExecutor.shutdown();
        try {
            if (!originExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                originExecutor.shutdownNow();
                originExecutor.awaitTermination(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            originExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
