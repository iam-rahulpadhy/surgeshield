package com.rahulreigns.surgeshield.coordination;

import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.CacheEntryView;
import com.rahulreigns.surgeshield.EntryState;
import com.rahulreigns.surgeshield.ResourceLimitException;
import com.rahulreigns.surgeshield.TimeSource;
import com.rahulreigns.surgeshield.UnknownTenantException;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.origin.OriginLoader;
import com.rahulreigns.surgeshield.origin.OriginResult;
import com.rahulreigns.surgeshield.ratelimit.TokenBucketRateLimiter;
import com.rahulreigns.surgeshield.refresh.BackgroundRefreshManager;
import com.rahulreigns.surgeshield.resilience.DownstreamConcurrencyLimiter;
import com.rahulreigns.surgeshield.resilience.TenantResiliencePolicy;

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
 * Coordinates incoming rate limiting, cache lookup, stale-while-revalidate background refresh,
 * per-key singleflight coalescing, bounded downstream concurrency, and stale-if-error fallback.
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
    private final TokenBucketRateLimiter rateLimiter;
    private final BackgroundRefreshManager refreshManager;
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
        this(cacheEngine, originLoader, config,
                Objects.requireNonNull(cacheEngine, "cacheEngine can't be null").timeSource());
    }

    public CacheCoordinator(
            CacheEngine<String, byte[]> cacheEngine,
            OriginLoader originLoader,
            CoordinatorConfig config,
            TimeSource timeSource) {
        this.cacheEngine = Objects.requireNonNull(cacheEngine, "cacheEngine can't be null");
        this.originLoader = Objects.requireNonNull(originLoader, "originLoader can't be null");
        this.config = Objects.requireNonNull(config, "config can't be null");
        TimeSource effectiveClock = Objects.requireNonNull(timeSource, "timeSource can't be null");
        this.concurrencyLimiter = new DownstreamConcurrencyLimiter(config);
        this.rateLimiter = new TokenBucketRateLimiter(
                config.defaultRateLimitPolicy(), config.perTenantRateLimitPolicies(), effectiveClock);
        this.refreshManager = new BackgroundRefreshManager(config, effectiveClock);
    }

    public GetOutcome get(String tenantId, String key) {
        if (tenantId == null || tenantId.isBlank()) {
            return GetOutcome.invalidRequest("tenantId can't be blank");
        }
        if (key == null || key.isBlank()) {
            return GetOutcome.invalidRequest("key can't be blank");
        }
        if (cacheEngine.isClosed()) {
            return GetOutcome.internalError("CacheEngine has been closed");
        }
        if (!cacheEngine.hasTenant(tenantId)) {
            return GetOutcome.unknownTenant(tenantId);
        }
        if (!rateLimiter.tryAcquire(tenantId)) {
            return GetOutcome.rateLimited("Rate limit exceeded for tenant: " + tenantId);
        }

        CacheEntryView<byte[]> view;
        try {
            view = cacheEngine.lookup(tenantId, key);
        } catch (UnknownTenantException e) {
            return GetOutcome.unknownTenant(tenantId);
        } catch (ResourceLimitException | IllegalArgumentException e) {
            return GetOutcome.invalidRequest(e.getMessage());
        } catch (IllegalStateException e) {
            return GetOutcome.internalError(e.getMessage());
        }

        if (view.state() == EntryState.FRESH) {
            return GetOutcome.hit(view.value());
        }

        TenantResiliencePolicy policy = config.tenantResiliencePolicy(tenantId);
        if (view.state() == EntryState.STALE && policy.staleWhileRevalidateEnabled()) {
            scheduleBackgroundRefresh(tenantId, key, policy);
            return GetOutcome.staleHit(view.value());
        }

        return executeOrJoinSingleflight(tenantId, key, policy);
    }

    private GetOutcome executeOrJoinSingleflight(
            String tenantId,
            String key,
            TenantResiliencePolicy policy) {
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
                return executeLeader(cacheKey, candidate, policy, false);
            }
            inFlightCount.decrementAndGet();
        }
        return awaitFollower(existing);
    }

    private void scheduleBackgroundRefresh(String tenantId, String key, TenantResiliencePolicy policy) {
        CacheKey cacheKey = new CacheKey(tenantId, key);
        if (inFlight.containsKey(cacheKey) || refreshManager.isInCooldown(cacheKey)) {
            return;
        }
        if (inFlightCount.incrementAndGet() > config.maxInFlightOperations()) {
            inFlightCount.decrementAndGet();
            return;
        }
        CompletableFuture<GetOutcome> candidate = new CompletableFuture<>();
        CompletableFuture<GetOutcome> existing = inFlight.putIfAbsent(cacheKey, candidate);
        if (existing != null) {
            inFlightCount.decrementAndGet();
            return;
        }
        boolean submitted = refreshManager.submit(() -> executeLeader(cacheKey, candidate, policy, true));
        if (!submitted) {
            if (inFlight.remove(cacheKey, candidate)) {
                inFlightCount.decrementAndGet();
            }
            candidate.complete(GetOutcome.overloaded("Background refresh capacity exhausted"));
        }
    }

    private GetOutcome executeLeader(
            CacheKey cacheKey,
            CompletableFuture<GetOutcome> future,
            TenantResiliencePolicy policy,
            boolean isBackgroundRefresh) {
        GetOutcome outcome = null;
        long loadToken = -1L;
        boolean hasLoadToken = false;
        try {
            // Recheck cache to avoid redundant origin fetches caused by registration races.
            CacheEntryView<byte[]> recheck = cacheEngine.lookup(cacheKey.tenantId(), cacheKey.key());
            if (recheck.state() == EntryState.FRESH) {
                outcome = GetOutcome.hit(recheck.value());
                return outcome;
            }

            loadToken = cacheEngine.beginLoad(cacheKey.tenantId(), cacheKey.key());
            hasLoadToken = true;

            Optional<DownstreamConcurrencyLimiter.Permit> maybePermit =
                    concurrencyLimiter.tryAcquire(cacheKey.tenantId());
            if (maybePermit.isEmpty()) {
                if (isBackgroundRefresh) {
                    refreshManager.recordFailure(cacheKey);
                }
                outcome = GetOutcome.overloaded("Downstream concurrency limit reached");
                return outcome;
            }

            OriginResult originResult = loadFromOriginBounded(
                    cacheKey.tenantId(), cacheKey.key(), maybePermit.get());
            if (originResult == null) {
                refreshManager.recordFailure(cacheKey);
                outcome = resolveFailureOutcome(
                        cacheKey, policy, isBackgroundRefresh, true, "Origin loader returned null");
                return outcome;
            }

            outcome = switch (originResult.status()) {
                case SUCCESS -> {
                    refreshManager.recordSuccess(cacheKey);
                    yield storeAndReturn(cacheKey.tenantId(), cacheKey.key(), originResult.value(), loadToken);
                }
                case NOT_FOUND -> {
                    refreshManager.recordFailure(cacheKey);
                    cacheEngine.dropIfLoadTokenValid(cacheKey.tenantId(), cacheKey.key(), loadToken);
                    yield GetOutcome.notFound();
                }
                case NON_RETRYABLE_FAILURE -> {
                    refreshManager.recordFailure(cacheKey);
                    cacheEngine.dropIfLoadTokenValid(cacheKey.tenantId(), cacheKey.key(), loadToken);
                    yield GetOutcome.upstreamFailure(originResult.errorMessage());
                }
                case TRANSIENT_FAILURE -> {
                    refreshManager.recordFailure(cacheKey);
                    yield resolveFailureOutcome(
                            cacheKey, policy, isBackgroundRefresh, true, originResult.errorMessage());
                }
            };
            return outcome;
        } catch (UnknownTenantException e) {
            outcome = GetOutcome.unknownTenant(cacheKey.tenantId());
            return outcome;
        } catch (ResourceLimitException | IllegalArgumentException e) {
            outcome = GetOutcome.invalidRequest(e.getMessage());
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
            if (inFlight.remove(cacheKey, future)) {
                inFlightCount.decrementAndGet();
            }
            future.complete(outcome != null
                    ? outcome
                    : GetOutcome.internalError("Leader completed without outcome"));
        }
    }

    private GetOutcome resolveFailureOutcome(
            CacheKey cacheKey,
            TenantResiliencePolicy policy,
            boolean isBackgroundRefresh,
            boolean eligibleForStaleFallback,
            String errorMessage) {
        if (!isBackgroundRefresh && eligibleForStaleFallback && policy.staleIfErrorEnabled()) {
            // Recheck retention deadline before serving stale; hard-expired data is never returned.
            CacheEntryView<byte[]> view = cacheEngine.inspect(cacheKey.tenantId(), cacheKey.key());
            if (view.state() == EntryState.FRESH) {
                return GetOutcome.hit(view.value());
            }
            if (view.state() == EntryState.STALE) {
                return GetOutcome.staleHit(view.value());
            }
        }
        return GetOutcome.upstreamFailure(errorMessage);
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

    public TokenBucketRateLimiter rateLimiter() {
        return rateLimiter;
    }

    public BackgroundRefreshManager refreshManager() {
        return refreshManager;
    }

    @Override
    public void close() {
        refreshManager.close();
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
