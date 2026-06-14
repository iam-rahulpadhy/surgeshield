package com.rahulreigns.surgeshield;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Multi-tenant cache registry managing isolated {@link TenantCache} instances.
 *
 * <p>Tenant registration, lookup, and removal are atomic via {@link ConcurrentHashMap}.
 * Operations targeting different tenants acquire only their target tenant's lock and never
 * contend on a shared global cache lock.
 */
public class CacheEngine<K, V> {
    private static final Duration DEFAULT_TTL = Duration.ofSeconds(10);
    private final ConcurrentHashMap<String, TenantCache<K, V>> tenants = new ConcurrentHashMap<>();

    private void nameCheck(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tenant name can't be empty");
        }
    }

    public void addTenant(String name, int capacity) {
        nameCheck(name);
        if (capacity <= 0) {
            throw new IllegalArgumentException("Tenant capacity can't be non-positive");
        }
        tenants.compute(name, (ignored, existing) -> {
            if (existing != null) {
                throw new IllegalStateException("Tenant already exists: " + name);
            }
            return new TenantCache<>(capacity, DEFAULT_TTL);
        });
    }

    public TenantCache<K, V> getTenant(String name) {
        nameCheck(name);
        return tenants.get(name);
    }

    public TenantCache<K, V> requireTenant(String name) {
        nameCheck(name);
        TenantCache<K, V> cache = tenants.get(name);
        if (cache == null) {
            throw new UnknownTenantException(name);
        }
        return cache;
    }

    /**
     * Removes the named tenant from the registry if present and invalidates its cache instance.
     * Any outstanding {@link TenantCache} reference clears its entries immediately and rejects
     * subsequent cache operations with {@link IllegalStateException}.
     */
    public void dropTenant(String name) {
        nameCheck(name);
        TenantCache<K, V> removed = tenants.remove(name);
        if (removed != null) {
            removed.invalidate();
        }
    }

    public boolean hasTenant(String name) {
        nameCheck(name);
        return tenants.containsKey(name);
    }

    public int tenantCount() {
        return tenants.size();
    }

    public Set<String> tenantNames() {
        return Set.copyOf(tenants.keySet());
    }

    public V get(String tenantName, K key) {
        return withTenant(tenantName, cache -> cache.get(key));
    }

    public void put(String tenantName, K key, V value) {
        withTenantVoid(tenantName, cache -> cache.put(key, value));
    }

    public void put(String tenantName, K key, V value, Duration ttl) {
        withTenantVoid(tenantName, cache -> cache.put(key, value, ttl));
    }

    public void drop(String tenantName, K key) {
        withTenantVoid(tenantName, cache -> cache.drop(key));
    }

    public void clearTenant(String tenantName) {
        withTenantVoid(tenantName, TenantCache::clear);
    }

    public int tenantSize(String tenantName) {
        return withTenant(tenantName, TenantCache::activeSize);
    }

    private <R> R withTenant(String tenantName, Function<TenantCache<K, V>, R> action) {
        TenantCache<K, V> cache = requireTenant(tenantName);
        try {
            return action.apply(cache);
        } catch (IllegalStateException e) {
            if (!cache.isActive()) {
                throw new UnknownTenantException(tenantName, e);
            }
            throw e;
        }
    }

    private void withTenantVoid(String tenantName, Consumer<TenantCache<K, V>> action) {
        withTenant(tenantName, cache -> {
            action.accept(cache);
            return null;
        });
    }
}
