package com.rahulreigns.surgeshield;

import java.util.function.LongSupplier;

/** One short synchronized section per admitted request. No sleeping or network I/O. */
final class TokenBucket {
    private final double capacity, refillPerSecond;
    private final LongSupplier clock;
    private double tokens;
    private long lastRefill;

    TokenBucket(int capacity, double refillPerSecond, LongSupplier clock) {
        if (capacity < 1 || !Double.isFinite(refillPerSecond) || refillPerSecond <= 0)
            throw new IllegalArgumentException("Invalid token bucket");
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
        this.clock = clock;
        this.tokens = capacity;
        this.lastRefill = clock.getAsLong();
    }

    synchronized boolean tryAcquire() {
        long now = clock.getAsLong();
        tokens = Math.min(capacity, tokens + Math.max(0, now - lastRefill) / 1e9 * refillPerSecond);
        lastRefill = now;
        if (tokens < 1) return false;
        tokens--;
        return true;
    }
}
