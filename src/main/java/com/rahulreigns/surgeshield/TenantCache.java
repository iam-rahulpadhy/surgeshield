package com.rahulreigns.surgeshield;

import com.rahulreigns.surgeshield.metrics.MetricsRegistry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe per-tenant LRU cache supporting freshness vs. hard-expiration deadlines,
 * payload size limits, and bounded active expiration sweeping.
 *
 * <p>All access to {@link #keyNodePairs}, the doubly-linked LRU list ({@link #head}, {@link #tail},
 * {@link #sweepCursor}, and node links), and {@link #active} is serialized by {@link #lock} so
 * map and list mutations occur atomically. Internal {@link Node} instances are never exposed.
 */
public class TenantCache<K, V> {
    private static final int EXPIRED_RECLAIM_SCAN_LIMIT = 16;
    private static final int EVICT_NONE = 0;
    private static final int EVICT_LAZY_EXPIRED = 1;
    private static final int EVICT_LRU = 2;

    private final String tenantId;
    private final MetricsRegistry metrics;
    private final int capacity;
    private final Duration defaultFreshTtl;
    private final Duration defaultStaleRetention;
    private final CacheConfig config;
    private final TimeSource timeSource;
    private final SizeEstimator<? super K> keySizeEstimator;
    private final SizeEstimator<? super V> valueSizeEstimator;
    private final Map<K, Node<K, V>> keyNodePairs = new HashMap<>();
    private final Node<K, V> head = new Node<>();
    private final Node<K, V> tail = new Node<>();
    private final ReentrantLock lock = new ReentrantLock();
    private Node<K, V> sweepCursor = head;
    private long mutationSequence = 0L;
    private final Map<K, Set<Long>> activeLoadTokens = new HashMap<>();
    private boolean active = true;

    TenantCache(int capacity, Duration defaultFreshTtl) {
        this(
                null,
                null,
                capacity,
                defaultFreshTtl,
                Duration.ZERO,
                CacheConfig.defaults(),
                TimeSource.system(),
                SizeEstimator.defaultEstimator(),
                SizeEstimator.defaultEstimator());
    }

    TenantCache(
            String tenantId,
            MetricsRegistry metrics,
            int capacity,
            Duration defaultFreshTtl,
            Duration defaultStaleRetention,
            CacheConfig config,
            TimeSource timeSource,
            SizeEstimator<? super K> keySizeEstimator,
            SizeEstimator<? super V> valueSizeEstimator) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Tenant capacity can't be non-positive");
        }
        Objects.requireNonNull(config, "config can't be null");
        Objects.requireNonNull(timeSource, "timeSource can't be null");
        Objects.requireNonNull(keySizeEstimator, "keySizeEstimator can't be null");
        Objects.requireNonNull(valueSizeEstimator, "valueSizeEstimator can't be null");
        if (capacity > config.maxEntriesPerTenant()) {
            throw new ResourceLimitException(
                    ResourceLimitException.LimitType.MAX_ENTRIES_PER_TENANT,
                    "Tenant capacity " + capacity + " exceeds maxEntriesPerTenant " + config.maxEntriesPerTenant());
        }
        config.validateFreshTtlNanos(defaultFreshTtl);
        config.validateStaleRetentionNanos(defaultStaleRetention);

        this.tenantId = tenantId;
        this.metrics = metrics;
        this.capacity = capacity;
        this.defaultFreshTtl = defaultFreshTtl;
        this.defaultStaleRetention = defaultStaleRetention;
        this.config = config;
        this.timeSource = timeSource;
        this.keySizeEstimator = keySizeEstimator;
        this.valueSizeEstimator = valueSizeEstimator;
        head.next = tail;
        tail.prev = head;
    }

    private void detachNode(Node<K, V> node) {
        if (sweepCursor == node) {
            sweepCursor = node.prev;
        }
        node.prev.next = node.next;
        node.next.prev = node.prev;
        node.prev = null;
        node.next = null;
    }

    private void insertNode(Node<K, V> node) {
        node.next = head.next;
        node.prev = head;
        head.next.prev = node;
        head.next = node;
    }

    private void promoteNode(Node<K, V> node) {
        detachNode(node);
        insertNode(node);
    }

    private void dropNode(Node<K, V> node) {
        keyNodePairs.remove(node.key);
        detachNode(node);
    }

    private int evictBeforeInsert(long nowNanos) {
        // Reclaim a hard-expired entry in a bounded LRU-end probe before evicting live/retained data.
        Node<K, V> probe = tail.prev;
        int steps = 0;
        while (probe != head && steps < EXPIRED_RECLAIM_SCAN_LIMIT) {
            Node<K, V> prev = probe.prev;
            if (isHardExpired(probe, nowNanos)) {
                dropNode(probe);
                return EVICT_LAZY_EXPIRED;
            }
            probe = prev;
            steps++;
        }
        Node<K, V> lru = tail.prev;
        if (lru != head) {
            dropNode(lru);
            return EVICT_LRU;
        }
        return EVICT_NONE;
    }

    private void clearEntries() {
        Node<K, V> current = head.next;
        while (current != tail) {
            Node<K, V> next = current.next;
            current.prev = null;
            current.next = null;
            current = next;
        }
        head.next = tail;
        tail.prev = head;
        sweepCursor = head;
        keyNodePairs.clear();
        mutationSequence++;
        activeLoadTokens.clear();
    }

    private void ensureActive() {
        if (!active) {
            throw new IllegalStateException("Tenant cache has been dropped");
        }
    }

    private void validateKey(K key) {
        if (key == null) {
            throw new IllegalArgumentException("key can't be null");
        }
        long keyBytes = keySizeEstimator.estimateBytes(key);
        if (keyBytes < 0) {
            throw new IllegalArgumentException("Estimated key size can't be negative");
        }
        if (keyBytes > config.maxKeyBytes()) {
            throw new ResourceLimitException(
                    ResourceLimitException.LimitType.MAX_KEY_SIZE,
                    "Key size " + keyBytes + " bytes exceeds maxKeyBytes " + config.maxKeyBytes());
        }
    }

    private void validateValue(V value) {
        if (value == null) {
            throw new IllegalArgumentException("value can't be null");
        }
        long valueBytes = valueSizeEstimator.estimateBytes(value);
        if (valueBytes < 0) {
            throw new IllegalArgumentException("Estimated value size can't be negative");
        }
        if (valueBytes > config.maxValueBytes()) {
            throw new ResourceLimitException(
                    ResourceLimitException.LimitType.MAX_VALUE_SIZE,
                    "Value size " + valueBytes + " bytes exceeds maxValueBytes " + config.maxValueBytes());
        }
    }

    private static boolean isHardExpired(Node<?, ?> node, long nowNanos) {
        return node.hardExpirationDeadlineNanos - nowNanos <= 0;
    }

    private static boolean isFresh(Node<?, ?> node, long nowNanos) {
        return node.freshnessDeadlineNanos - nowNanos > 0;
    }

    public void put(K key, V value, Duration freshTtl, Duration staleRetention) {
        validateKey(key);
        validateValue(value);
        long freshNanos = config.validateFreshTtlNanos(freshTtl);
        long staleNanos = config.validateStaleRetentionNanos(staleRetention);
        long totalRetentionNanos = addRetentionNanos(freshNanos, staleNanos);

        int evictionOutcome = EVICT_NONE;
        lock.lock();
        try {
            ensureActive();
            mutationSequence++;
            activeLoadTokens.remove(key);
            evictionOutcome = upsertEntry(key, value, freshNanos, totalRetentionNanos);
        } finally {
            lock.unlock();
        }
        recordEviction(evictionOutcome);
    }

    private void recordEviction(int evictionOutcome) {
        if (metrics == null || evictionOutcome == EVICT_NONE) {
            return;
        }
        if (evictionOutcome == EVICT_LAZY_EXPIRED) {
            metrics.recordLazyExpiration(tenantId, 1L);
        } else if (evictionOutcome == EVICT_LRU) {
            metrics.recordLruEviction(tenantId, 1L);
        }
    }

    private static long addRetentionNanos(long freshNanos, long staleNanos) {
        try {
            return Math.addExact(freshNanos, staleNanos);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Combined freshTtl and staleRetention exceed nanosecond bounds", e);
        }
    }

    private int upsertEntry(K key, V value, long freshNanos, long totalRetentionNanos) {
        long now = timeSource.nanoTime();
        long freshnessDeadline = now + freshNanos;
        long hardExpirationDeadline = now + totalRetentionNanos;

        int evictionOutcome = EVICT_NONE;
        Node<K, V> node = keyNodePairs.get(key);
        if (node != null) {
            node.value = value;
            node.freshnessDeadlineNanos = freshnessDeadline;
            node.hardExpirationDeadlineNanos = hardExpirationDeadline;
            promoteNode(node);
        } else {
            if (keyNodePairs.size() == capacity) {
                evictionOutcome = evictBeforeInsert(now);
            }
            node = new Node<>(key, value, freshnessDeadline, hardExpirationDeadline);
            keyNodePairs.put(key, node);
            insertNode(node);
        }
        return evictionOutcome;
    }

    public void put(K key, V value, Duration freshTtl) {
        this.put(key, value, freshTtl, this.defaultStaleRetention);
    }

    public void put(K key, V value) {
        this.put(key, value, this.defaultFreshTtl, this.defaultStaleRetention);
    }

    public V get(K key) {
        validateKey(key);

        boolean lazyExpired = false;
        lock.lock();
        try {
            ensureActive();
            Node<K, V> node = keyNodePairs.get(key);
            if (node == null) {
                return null;
            }
            long now = timeSource.nanoTime();
            if (isHardExpired(node, now)) {
                dropNode(node);
                lazyExpired = true;
                return null;
            }
            if (!isFresh(node, now)) {
                // Stale-but-retained entries are kept for later fallback inspection but never returned as fresh.
                return null;
            }
            promoteNode(node);
            return node.value;
        } finally {
            lock.unlock();
            if (lazyExpired && metrics != null) {
                metrics.recordLazyExpiration(tenantId, 1L);
            }
        }
    }

    /**
     * Inspects an entry's lifecycle state and retained payload without promoting items.
     * Hard-expired entries are lazily evicted and never returned.
     */
    public CacheEntryView<V> inspect(K key) {
        return lookupInternal(key, false);
    }

    /**
     * Looks up an entry's lifecycle state and retained payload, promoting fresh entries in LRU order
     * while leaving stale entries unpromoted and lazily evicting hard-expired entries.
     */
    public CacheEntryView<V> lookup(K key) {
        return lookupInternal(key, true);
    }

    private CacheEntryView<V> lookupInternal(K key, boolean promoteFresh) {
        validateKey(key);

        boolean lazyExpired = false;
        lock.lock();
        try {
            ensureActive();
            Node<K, V> node = keyNodePairs.get(key);
            if (node == null) {
                return new CacheEntryView<>(EntryState.ABSENT, null, 0L, 0L);
            }
            long now = timeSource.nanoTime();
            if (isHardExpired(node, now)) {
                dropNode(node);
                lazyExpired = true;
                return new CacheEntryView<>(EntryState.HARD_EXPIRED, null, 0L, 0L);
            }
            EntryState state = isFresh(node, now) ? EntryState.FRESH : EntryState.STALE;
            if (promoteFresh && state == EntryState.FRESH) {
                promoteNode(node);
            }
            return new CacheEntryView<>(
                    state, node.value, node.freshnessDeadlineNanos, node.hardExpirationDeadlineNanos);
        } finally {
            lock.unlock();
            if (lazyExpired && metrics != null) {
                metrics.recordLazyExpiration(tenantId, 1L);
            }
        }
    }

    public void drop(K key) {
        validateKey(key);

        lock.lock();
        try {
            ensureActive();
            mutationSequence++;
            activeLoadTokens.remove(key);
            Node<K, V> node = keyNodePairs.remove(key);
            if (node != null) {
                detachNode(node);
            }
        } finally {
            lock.unlock();
        }
    }

    public void clear() {
        lock.lock();
        try {
            ensureActive();
            clearEntries();
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try {
            return keyNodePairs.size();
        } finally {
            lock.unlock();
        }
    }

    public int capacity() {
        return capacity;
    }

    public Duration defaultFreshTtl() {
        return defaultFreshTtl;
    }

    public Duration defaultStaleRetention() {
        return defaultStaleRetention;
    }

    public boolean isActive() {
        lock.lock();
        try {
            return active;
        } finally {
            lock.unlock();
        }
    }

    long beginLoad(K key) {
        validateKey(key);
        lock.lock();
        try {
            ensureActive();
            long token = ++mutationSequence;
            activeLoadTokens.computeIfAbsent(key, ignored -> new HashSet<>()).add(token);
            return token;
        } finally {
            lock.unlock();
        }
    }

    boolean putIfLoadTokenValid(K key, V value, long expectedToken) {
        validateKey(key);
        validateValue(value);
        long freshNanos = config.validateFreshTtlNanos(defaultFreshTtl);
        long staleNanos = config.validateStaleRetentionNanos(defaultStaleRetention);
        long totalRetentionNanos = addRetentionNanos(freshNanos, staleNanos);

        int evictionOutcome = EVICT_NONE;
        boolean stored = false;
        lock.lock();
        try {
            ensureActive();
            if (!consumeLoadTokenLocked(key, expectedToken)) {
                return false;
            }
            mutationSequence++;
            evictionOutcome = upsertEntry(key, value, freshNanos, totalRetentionNanos);
            stored = true;
            return true;
        } finally {
            lock.unlock();
            if (stored) {
                recordEviction(evictionOutcome);
            }
        }
    }

    boolean dropIfLoadTokenValid(K key, long expectedToken) {
        validateKey(key);
        lock.lock();
        try {
            ensureActive();
            if (!consumeLoadTokenLocked(key, expectedToken)) {
                return false;
            }
            mutationSequence++;
            Node<K, V> node = keyNodePairs.remove(key);
            if (node != null) {
                detachNode(node);
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    void cancelLoad(K key, long expectedToken) {
        if (key == null) {
            return;
        }
        lock.lock();
        try {
            consumeLoadTokenLocked(key, expectedToken);
        } finally {
            lock.unlock();
        }
    }

    private boolean consumeLoadTokenLocked(K key, long expectedToken) {
        Set<Long> tokens = activeLoadTokens.get(key);
        if (tokens == null || !tokens.remove(expectedToken)) {
            return false;
        }
        if (tokens.isEmpty()) {
            activeLoadTokens.remove(key);
        }
        return true;
    }

    int sweepExpired(int maxScan, long nowNanos) {
        if (maxScan <= 0) {
            return 0;
        }
        int removed = 0;
        lock.lock();
        try {
            if (!active || keyNodePairs.isEmpty()) {
                return 0;
            }
            int remaining = Math.min(maxScan, keyNodePairs.size());
            while (remaining > 0 && !keyNodePairs.isEmpty()) {
                if (sweepCursor == head) {
                    sweepCursor = tail.prev;
                    if (sweepCursor == head) {
                        break;
                    }
                }
                Node<K, V> candidate = sweepCursor;
                sweepCursor = candidate.prev;
                remaining--;
                if (isHardExpired(candidate, nowNanos)) {
                    dropNode(candidate);
                    removed++;
                }
            }
            return removed;
        } finally {
            lock.unlock();
            if (removed > 0 && metrics != null) {
                metrics.recordActiveExpiration(tenantId, removed);
            }
        }
    }

    /**
     * Marks this tenant cache inactive and releases all cached entries.
     * Subsequent operations on an outstanding reference fail fast with {@link IllegalStateException}.
     */
    void invalidate() {
        lock.lock();
        try {
            if (active) {
                active = false;
                clearEntries();
            }
        } finally {
            lock.unlock();
        }
    }

    int activeSize() {
        lock.lock();
        try {
            ensureActive();
            return keyNodePairs.size();
        } finally {
            lock.unlock();
        }
    }

    List<K> keysInMruOrder() {
        lock.lock();
        try {
            List<K> keys = new ArrayList<>(keyNodePairs.size());
            Node<K, V> current = head.next;
            while (current != tail) {
                keys.add(current.key);
                current = current.next;
            }
            return List.copyOf(keys);
        } finally {
            lock.unlock();
        }
    }

    void verifyInvariants() {
        lock.lock();
        try {
            if (head.prev != null || tail.next != null) {
                throw new AssertionError("Sentinel boundary pointers corrupted");
            }
            int mapSize = keyNodePairs.size();
            if (mapSize > capacity) {
                throw new AssertionError("Size " + mapSize + " exceeds capacity " + capacity);
            }
            if (!active && (mapSize != 0 || !activeLoadTokens.isEmpty())) {
                throw new AssertionError("Inactive tenant cache must be empty, found size " + mapSize);
            }
            verifyForwardChain(mapSize);
            verifyBackwardChain(mapSize);
        } finally {
            lock.unlock();
        }
    }

    private void verifyForwardChain(int expectedSize) {
        Set<K> seen = new HashSet<>(expectedSize);
        Node<K, V> prev = head;
        Node<K, V> current = head.next;
        int count = 0;
        boolean cursorFound = (sweepCursor == head);
        while (current != tail) {
            if (current == null || current == head) {
                throw new AssertionError("Invalid node in forward traversal");
            }
            if (++count > expectedSize) {
                throw new AssertionError("Cycle or unmapped nodes detected in forward traversal");
            }
            if (current.prev != prev || prev.next != current) {
                throw new AssertionError("Inconsistent doubly-linked pointers at key " + current.key);
            }
            if (current.key == null || current.value == null) {
                throw new AssertionError("Data node has null key or value");
            }
            if (!seen.add(current.key)) {
                throw new AssertionError("Duplicate key in linked list: " + current.key);
            }
            if (keyNodePairs.get(current.key) != current) {
                throw new AssertionError("Map entry mismatch for key " + current.key);
            }
            if (current == sweepCursor) {
                cursorFound = true;
            }
            prev = current;
            current = current.next;
        }
        if (!cursorFound) {
            throw new AssertionError("sweepCursor does not point to head or an active linked node");
        }
        if (tail.prev != prev || prev.next != tail) {
            throw new AssertionError("Tail sentinel link mismatch");
        }
        if (count != expectedSize) {
            throw new AssertionError("Linked-list count " + count + " != map size " + expectedSize);
        }
    }

    private void verifyBackwardChain(int expectedSize) {
        int count = 0;
        Node<K, V> next = tail;
        Node<K, V> back = tail.prev;
        while (back != head) {
            if (back == null || back == tail) {
                throw new AssertionError("Invalid node in backward traversal");
            }
            if (++count > expectedSize) {
                throw new AssertionError("Cycle detected in backward traversal");
            }
            if (back.next != next || next.prev != back) {
                throw new AssertionError("Inconsistent backward link at key " + back.key);
            }
            next = back;
            back = back.prev;
        }
        if (count != expectedSize) {
            throw new AssertionError("Backward traversal count " + count + " != map size " + expectedSize);
        }
    }
}
