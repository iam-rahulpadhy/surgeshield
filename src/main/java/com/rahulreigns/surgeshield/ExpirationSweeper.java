package com.rahulreigns.surgeshield;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * Coordinates periodic bounded sweeping of hard-expired entries using a
 * single-threaded {@link ScheduledExecutorService}.
 *
 * <p>Sweep exceptions are isolated so a transient failure never terminates the
 * scheduled background task.
 */
final class ExpirationSweeper implements AutoCloseable {
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

    private final IntSupplier sweepAction;
    private final Consumer<Throwable> errorHandler;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    ExpirationSweeper(long intervalNanos, IntSupplier sweepAction, Consumer<Throwable> errorHandler) {
        this.sweepAction = Objects.requireNonNull(sweepAction, "sweepAction can't be null");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler can't be null");
        if (intervalNanos > 0) {
            this.executor = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("surgeshield-ttl-sweeper").daemon(true).factory());
            this.executor.scheduleWithFixedDelay(
                    this::runSweepSafely, intervalNanos, intervalNanos, TimeUnit.NANOSECONDS);
        } else {
            this.executor = null;
        }
    }

    int sweepOnce() {
        return sweepAction.getAsInt();
    }

    private void runSweepSafely() {
        if (closed.get()) {
            return;
        }
        try {
            sweepAction.getAsInt();
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            errorHandler.accept(t);
        }
    }

    boolean isClosed() {
        return closed.get();
    }

    boolean isExecutorTerminated() {
        return executor == null || executor.isTerminated();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true) || executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                executor.shutdownNow();
                executor.awaitTermination(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
