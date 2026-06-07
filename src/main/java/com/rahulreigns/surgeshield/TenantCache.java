package com.rahulreigns.surgeshield;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

public class TenantCache<K, V> {
    private final int capacity;
    private final Duration defaultTtl;
    private final Map<K, Node<K, V>> keyNodePairs = new HashMap<>();
    private final Node<K, V> head = new Node<>();
    private final Node<K, V> tail = new Node<>();

    TenantCache(int capacity, Duration defaultTtl) {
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
        detachNode(node);
        keyNodePairs.remove(node.key);
    }

    public void put(K key, V value, Duration ttl) {
        if (key == null) throw new IllegalArgumentException("key can't be null");
        if (value == null) throw new IllegalArgumentException("value can't be null");
        if (ttl == null || !ttl.isPositive()) throw new IllegalArgumentException("ttl must be positive");

        Node<K, V> node = keyNodePairs.get(key);
        if (node != null) {
            node.value = value;
            node.expirationDeadlineNanos = System.nanoTime() + ttl.toNanos();
            promoteNode(node);
        } else {
            if (keyNodePairs.size() == capacity) {
                dropNode(tail.prev);
            }
            node = new Node<>(key, value, System.nanoTime() + ttl.toNanos());
            keyNodePairs.put(key, node);
            insertNode(node);
        }
    }

    public void put(K key, V value) {
        this.put(key, value, this.defaultTtl);
    }

    public V get(K key) {
        if (key == null) throw new IllegalArgumentException("key can't be null");
        Node<K, V> node = keyNodePairs.get(key);
        if (node != null) {
            if (node.expirationDeadlineNanos - System.nanoTime() <= 0) {
                dropNode(node);
                return null;
            } else {
                promoteNode(node);
                return node.value;
            }
        } else return null;
    }

    public void drop(K key) {
        if (key == null) throw new IllegalArgumentException("key can't be null");
        Node<K, V> node = keyNodePairs.remove(key);
        if (node != null) detachNode(node);
    }
}
