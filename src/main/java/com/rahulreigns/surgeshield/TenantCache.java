package com.rahulreigns.surgeshield;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe per-tenant LRU cache with lazy TTL expiration.
 *
 * <p>All access to {@link #keyNodePairs}, the doubly-linked LRU list ({@link #head}, {@link #tail},
 * and node links), and {@link #active} is serialized by {@link #lock} so map and list mutations
 * occur atomically. Internal {@link Node} instances are never exposed to callers.
 */
public class TenantCache<K, V> {
    private final int capacity;
    private final Duration defaultTtl;
    private final Map<K, Node<K, V>> keyNodePairs = new HashMap<>();
    private final Node<K, V> head = new Node<>();
    private final Node<K, V> tail = new Node<>();
    private final ReentrantLock lock = new ReentrantLock();
    private boolean active = true;

    TenantCache(int capacity, Duration defaultTtl) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Tenant capacity can't be non-positive");
        }
        if (defaultTtl == null || !defaultTtl.isPositive()) {
            throw new IllegalArgumentException("Default TTL must be positive");
        }
        defaultTtl.toNanos();
        this.capacity = capacity;
        this.defaultTtl = defaultTtl;
        head.next = tail;
        tail.prev = head;
    }

    private void detachNode(Node<K, V> node) {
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

    private void evictLruNode() {
        Node<K, V> lru = tail.prev;
        if (lru != head) {
            dropNode(lru);
        }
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
        keyNodePairs.clear();
    }

    private void ensureActive() {
        if (!active) {
            throw new IllegalStateException("Tenant cache has been dropped");
        }
    }

    public void put(K key, V value, Duration ttl) {
        if (key == null) throw new IllegalArgumentException("key can't be null");
        if (value == null) throw new IllegalArgumentException("value can't be null");
        if (ttl == null || !ttl.isPositive()) throw new IllegalArgumentException("ttl must be positive");
        long ttlNanos = ttl.toNanos();

        lock.lock();
        try {
            ensureActive();
            long expirationDeadlineNanos = System.nanoTime() + ttlNanos;
            Node<K, V> node = keyNodePairs.get(key);
            if (node != null) {
                node.value = value;
                node.expirationDeadlineNanos = expirationDeadlineNanos;
                promoteNode(node);
            } else {
                if (keyNodePairs.size() == capacity) {
                    evictLruNode();
                }
                node = new Node<>(key, value, expirationDeadlineNanos);
                keyNodePairs.put(key, node);
                insertNode(node);
            }
        } finally {
            lock.unlock();
        }
    }

    public void put(K key, V value) {
        this.put(key, value, this.defaultTtl);
    }

    public V get(K key) {
        if (key == null) throw new IllegalArgumentException("key can't be null");

        lock.lock();
        try {
            ensureActive();
            Node<K, V> node = keyNodePairs.get(key);
            if (node == null) {
                return null;
            }
            if (node.expirationDeadlineNanos - System.nanoTime() <= 0) {
                dropNode(node);
                return null;
            }
            promoteNode(node);
            return node.value;
        } finally {
            lock.unlock();
        }
    }

    public void drop(K key) {
        if (key == null) throw new IllegalArgumentException("key can't be null");

        lock.lock();
        try {
            ensureActive();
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

    public boolean isActive() {
        lock.lock();
        try {
            return active;
        } finally {
            lock.unlock();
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
            if (!active && mapSize != 0) {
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
            prev = current;
            current = current.next;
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
