package com.rahulreigns.surgeshield.resilience;

import com.rahulreigns.surgeshield.config.CoordinatorConfig;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Enforces bounded global and per-tenant downstream concurrency using fair {@link Semaphore}s.
 *
 * <p>Permits are always acquired per-tenant first and global second within a shared acquisition
 * deadline so one throttled tenant never monopolizes global downstream capacity while waiting on
 * its own limit. Partial acquisitions are immediately released on timeout, waiter overflow, or
 * thread interruption.
 */
public final class DownstreamConcurrencyLimiter {
    private final CoordinatorConfig config;
    private final Semaphore globalSemaphore;
    private final ConcurrentHashMap<String, Semaphore> tenantSemaphores = new ConcurrentHashMap<>();
    private final AtomicInteger waitingAcquires = new AtomicInteger();
    private final AtomicInteger activePermits = new AtomicInteger();
    private final AtomicInteger peakActivePermits = new AtomicInteger();

    public DownstreamConcurrencyLimiter(CoordinatorConfig config) {
        this.config = Objects.requireNonNull(config, "config can't be null");
        this.globalSemaphore = new Semaphore(config.globalMaxConcurrentFetches(), true);
    }

    public Optional<Permit> tryAcquire(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId can't be blank");
        }
        Semaphore tenantSem = tenantSemaphores.computeIfAbsent(
                tenantId, id -> new Semaphore(config.tenantMaxConcurrentFetches(id), true));

        long timeoutNanos = config.permitAcquireTimeout().toNanos();
        long deadline = timeoutNanos > 0 ? System.nanoTime() + timeoutNanos : 0L;

        if (!acquireWithTimeout(tenantSem, timeoutNanos)) {
            return Optional.empty();
        }

        boolean acquiredGlobal = false;
        try {
            long remainingNanos = timeoutNanos > 0 ? Math.max(0L, deadline - System.nanoTime()) : 0L;
            acquiredGlobal = acquireWithTimeout(globalSemaphore, remainingNanos);
            if (!acquiredGlobal) {
                return Optional.empty();
            }
            int active = activePermits.incrementAndGet();
            peakActivePermits.accumulateAndGet(active, Math::max);
            return Optional.of(new Permit(tenantSem));
        } finally {
            if (!acquiredGlobal) {
                tenantSem.release();
            }
        }
    }

    private boolean acquireWithTimeout(Semaphore semaphore, long timeoutNanos) {
        if (semaphore.tryAcquire()) {
            return true;
        }
        if (timeoutNanos <= 0) {
            return false;
        }
        if (waitingAcquires.incrementAndGet() > config.maxConcurrentOriginWaiters()) {
            waitingAcquires.decrementAndGet();
            return false;
        }
        try {
            return semaphore.tryAcquire(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            waitingAcquires.decrementAndGet();
        }
    }

    public int availableGlobalPermits() {
        return globalSemaphore.availablePermits();
    }

    public int availableTenantPermits(String tenantId) {
        Semaphore sem = tenantSemaphores.get(tenantId);
        return sem == null ? config.tenantMaxConcurrentFetches(tenantId) : sem.availablePermits();
    }

    public int activePermits() {
        return activePermits.get();
    }

    public int peakActivePermits() {
        return peakActivePermits.get();
    }

    public int waitingAcquires() {
        return waitingAcquires.get();
    }

    /**
     * Acquired global and per-tenant concurrency permit pair; must be closed on all paths.
     */
    public final class Permit implements AutoCloseable {
        private final Semaphore tenantSemaphore;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private Permit(Semaphore tenantSemaphore) {
            this.tenantSemaphore = tenantSemaphore;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                activePermits.decrementAndGet();
                globalSemaphore.release();
                tenantSemaphore.release();
            }
        }
    }
}
