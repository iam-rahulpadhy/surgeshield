package com.rahulreigns.surgeshield;

import java.util.LinkedHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.nio.charset.StandardCharsets;

/** An access-ordered map is the standard-library equivalent of a hash map + LRU list. */
final class TenantCache {
    static final int MAX_VALUE_BYTES = 2048;
    enum State { FRESH, STALE, MISS }
    record View(State state, String value) {}
    record Stats(int entries, long evictions, long expirations) {}
    private static final class Entry {
        final String value;
        final long loadedAt;
        long lastRefreshAttempt;
        boolean refreshAttempted;
        Entry(String value, long loadedAt) { this.value = value; this.loadedAt = loadedAt; }
    }

    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private final ReentrantLock lock = new ReentrantLock();
    private final int capacity;
    private final long freshNanos, retentionNanos;
    private final LongSupplier clock;
    private long evictions, expirations;

    TenantCache(int capacity, long freshNanos, long staleNanos, LongSupplier clock) {
        if (capacity < 1 || capacity > 4096 || freshNanos <= 0 || staleNanos < 0
                || freshNanos > 86_400_000_000_000L || staleNanos > 86_400_000_000_000L)
            throw new IllegalArgumentException("Invalid cache limits");
        this.capacity = capacity;
        this.freshNanos = freshNanos;
        this.retentionNanos = freshNanos + staleNanos;
        this.clock = clock;
    }

    View lookup(String key) {
        lock.lock();
        try {
            Entry e = entries.get(key); // access-order GET modifies the linked list
            if (e == null) return new View(State.MISS, null);
            long age = clock.getAsLong() - e.loadedAt;
            if (age >= retentionNanos) {
                entries.remove(key); expirations++;
                return new View(State.MISS, null);
            }
            return new View(age < freshNanos ? State.FRESH : State.STALE, e.value);
        } finally { lock.unlock(); }
    }

    void put(String key, String value) { putAt(key, value, clock.getAsLong()); }

    // Package-private: the benchmark can seed entries of a known age without sleeping.
    void putAt(String key, String value, long loadedAt) {
        if (!validKey(key) || value == null || value.getBytes(StandardCharsets.UTF_8).length > MAX_VALUE_BYTES)
            throw new IllegalArgumentException("Invalid key or oversized value");
        lock.lock();
        try {
            entries.put(key, new Entry(value, loadedAt));
            if (entries.size() > capacity) {
                var it = entries.keySet().iterator(); it.next(); it.remove(); evictions++;
            }
        } finally { lock.unlock(); }
    }

    void remove(String key) {
        lock.lock();
        try { entries.remove(key); } finally { lock.unlock(); }
    }

    /** Cooldown is kept in the entry itself, so it cannot grow into another unbounded map. */
    boolean claimRefresh(String key, long cooldownNanos) {
        lock.lock();
        try {
            Entry e = entries.get(key);
            long now = clock.getAsLong();
            if (e == null || now - e.loadedAt < freshNanos || now - e.loadedAt >= retentionNanos)
                return false;
            if (e.refreshAttempted && now - e.lastRefreshAttempt < cooldownNanos) return false;
            e.refreshAttempted = true; e.lastRefreshAttempt = now;
            return true;
        } finally { lock.unlock(); }
    }

    void sweep() {
        lock.lock();
        try { sweepLocked(); } finally { lock.unlock(); }
    }

    private void sweepLocked() {
        long now = clock.getAsLong();
        var it = entries.values().iterator();
        while (it.hasNext()) {
            if (now - it.next().loadedAt >= retentionNanos) { it.remove(); expirations++; }
        }
    }

    Stats stats() {
        lock.lock();
        try { return new Stats(entries.size(), evictions, expirations); }
        finally { lock.unlock(); }
    }

    static boolean validKey(String key) { return key != null && key.matches("[A-Za-z0-9_-]{1,80}"); }
}
