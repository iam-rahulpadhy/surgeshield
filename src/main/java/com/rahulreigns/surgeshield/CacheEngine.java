package com.rahulreigns.surgeshield;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

public class CacheEngine<K, V> {
    private static final Duration DEFAULT_TTL = Duration.ofSeconds(10);
    private final Map<String, TenantCache<K, V>> tenants = new HashMap<>();

    private void nameCheck(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("Tenant name can't be empty");
    }

    public void addTenant(String name, int capacity) {
        nameCheck(name);
        if (capacity <= 0) throw new IllegalArgumentException("Tenant capacity can't be non-positive");
        if (tenants.containsKey(name)) throw new IllegalStateException("Tenant already exists");
        tenants.put(name, new TenantCache<>(capacity, DEFAULT_TTL));
    }

    public TenantCache<K, V> getTenant(String name) {
        nameCheck(name);
        return tenants.get(name);
    }

    public void dropTenant(String name) {
        nameCheck(name);
        tenants.remove(name);
    }
}
