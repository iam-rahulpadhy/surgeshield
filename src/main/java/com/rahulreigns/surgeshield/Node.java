package com.rahulreigns.surgeshield;

class Node<K, V> {
    final K key;
    V value;
    Node<K, V> next;
    Node<K, V> prev;
    long expirationDeadlineNanos;

    Node(K key, V value, long expirationDeadlineNanos) {
        this.key = key;
        this.value = value;
        this.expirationDeadlineNanos = expirationDeadlineNanos;
    }

    Node() {
        this(null, null, 0);
    }
}
