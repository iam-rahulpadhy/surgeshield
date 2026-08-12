package com.rahulreigns.surgeshield.refresh;

import com.rahulreigns.surgeshield.TimeSource;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.coordination.CacheKey;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bounded asynchronous refresh executor with per-key failure cooldown and bounded
 * exponential backoff to prevent repeated upstream failures from triggering refresh storms.
 */
public final class BackgroundRefreshManager implements AutoCloseable {
    private static final int MAX_EXPONENTIAL_SHIFT = 30;

    private final TimeSource timeSource;
    private final long baseCooldownNanos;
    private final long maxBackoffNanos;
    private final int maxTrackedBackoffs;
    private final ThreadPoolExecutor executor;
    private final ConcurrentHashMap<CacheKey, BackoffState> backoffStates = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public BackgroundRefreshManager(CoordinatorConfig config, TimeSource timeSource) {
        Objects.requireNonNull(config, "config can't be null");
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource can't be null");
        this.baseCooldownNanos = config.refreshFailureCooldown().toNanos();
        this.maxBackoffNanos = config.refreshMaxBackoff().toNanos();
        this.maxTrackedBackoffs = config.maxInFlightOperations();
        this.executor = new ThreadPoolExecutor(
                config.refreshMaxConcurrency(),
                config.refreshMaxConcurrency(),
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.refreshQueueCapacity()),
                Thread.ofPlatform().name("surgeshield-refresh-", 0).daemon(true).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    public boolean isInCooldown(CacheKey key) {
        if (baseCooldownNanos <= 0) {
            return false;
        }
        BackoffState state = backoffStates.get(key);
        if (state == null) {
            return false;
        }
        long now = timeSource.nanoTime();
        if (state.nextAllowedAtNanos() - now > 0) {
            return true;
        }
        return false;
    }

    public void recordSuccess(CacheKey key) {
        backoffStates.remove(key);
    }

    public void recordFailure(CacheKey key) {
        if (baseCooldownNanos <= 0) {
            return;
        }
        long now = timeSource.nanoTime();
        if (backoffStates.size() >= maxTrackedBackoffs && !backoffStates.containsKey(key)) {
            pruneExpiredBackoffs(now);
            if (backoffStates.size() >= maxTrackedBackoffs) {
                return;
            }
        }
        backoffStates.compute(key, (ignored, prev) -> {
            int failures = prev == null ? 1 : prev.consecutiveFailures() + 1;
            long delayNanos = computeBackoffNanos(failures);
            return new BackoffState(failures, now + delayNanos);
        });
    }

    public boolean submit(Runnable refreshTask) {
        Objects.requireNonNull(refreshTask, "refreshTask can't be null");
        if (closed.get()) {
            return false;
        }
        try {
            executor.execute(() -> runSafely(refreshTask));
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    public boolean isShutdown() {
        return executor.isShutdown();
    }

    public boolean isTerminated() {
        return executor.isTerminated();
    }

    public int activeRefreshCount() {
        return executor.getActiveCount();
    }

    public int queuedRefreshCount() {
        return executor.getQueue().size();
    }

    private long computeBackoffNanos(int consecutiveFailures) {
        int shift = Math.min(MAX_EXPONENTIAL_SHIFT, Math.max(0, consecutiveFailures - 1));
        long multiplier = 1L << shift;
        if (baseCooldownNanos > maxBackoffNanos / multiplier) {
            return maxBackoffNanos;
        }
        return Math.min(maxBackoffNanos, baseCooldownNanos * multiplier);
    }

    private void pruneExpiredBackoffs(long now) {
        Iterator<Map.Entry<CacheKey, BackoffState>> it = backoffStates.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<CacheKey, BackoffState> entry = it.next();
            if (entry.getValue().nextAllowedAtNanos() - now <= 0) {
                it.remove();
            }
        }
    }

    private static void runSafely(Runnable task) {
        try {
            task.run();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            // Singleflight leader completion already handles failures without killing pool worker.
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record BackoffState(int consecutiveFailures, long nextAllowedAtNanos) {
    }
}
