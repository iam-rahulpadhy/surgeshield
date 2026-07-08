package com.rahulreigns.surgeshield;

class Node<K, V> {
    final K key;
    V value;
    Node<K, V> next;
    Node<K, V> prev;
    long freshnessDeadlineNanos;
    long hardExpirationDeadlineNanos;

    Node(K key, V value, long freshnessDeadlineNanos, long hardExpirationDeadlineNanos) {
        this.key = key;
        this.value = value;
        this.freshnessDeadlineNanos = freshnessDeadlineNanos;
        this.hardExpirationDeadlineNanos = hardExpirationDeadlineNanos;
    }

    Node() {
        this(null, null, 0L, 0L);
    }
}
