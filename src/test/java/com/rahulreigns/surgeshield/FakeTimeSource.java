package com.rahulreigns.surgeshield;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe deterministic monotonic {@link TimeSource} for testing TTL boundaries and wraparound.
 */
public final class FakeTimeSource implements TimeSource {
    private final AtomicLong currentNanos;

    public FakeTimeSource(long initialNanos) {
        this.currentNanos = new AtomicLong(initialNanos);
    }

    @Override
    public long nanoTime() {
        return currentNanos.get();
    }

    public long advanceNanos(long deltaNanos) {
        if (deltaNanos < 0) {
            throw new IllegalArgumentException("Monotonic time cannot move backwards");
        }
        return currentNanos.addAndGet(deltaNanos);
    }

    public long advance(Duration duration) {
        return advanceNanos(duration.toNanos());
    }
}
