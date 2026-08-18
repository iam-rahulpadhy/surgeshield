package com.rahulreigns.surgeshield;

import com.rahulreigns.surgeshield.metrics.MetricsRegistry;
import com.rahulreigns.surgeshield.metrics.MetricsSnapshot;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Multi-tenant cache engine managing isolated {@link TenantCache} instances, aggregate
 * resource budgets, and scheduled background expiration sweeping.
 *
 * <p>Tenant cache operations look up the target {@link TenantCache} without acquiring
 * {@link #tenantLifecycleLock}, so independent tenants do not contend on a shared cache lock.
 */
public class CacheEngine<K, V> implements AutoCloseable {
    private final CacheConfig config;
    private final TimeSource timeSource;
    private final SizeEstimator<? super K> keySizeEstimator;
    private final SizeEstimator<? super V> valueSizeEstimator;
    private final MetricsRegistry metricsRegistry;
    private final ConcurrentHashMap<String, TenantCache<K, V>> tenants = new ConcurrentHashMap<>();
    private final ReentrantLock tenantLifecycleLock = new ReentrantLock();
    private final ExpirationSweeper sweeper;
    private long allocatedCapacity = 0L;
    private volatile boolean closed = false;

    public CacheEngine() {
        this(CacheConfig.defaults(), TimeSource.system(),
                SizeEstimator.defaultEstimator(), SizeEstimator.defaultEstimator());
    }

    public CacheEngine(CacheConfig config) {
        this(config, TimeSource.system(),
                SizeEstimator.defaultEstimator(), SizeEstimator.defaultEstimator());
    }

    public CacheEngine(CacheConfig config, TimeSource timeSource) {
        this(config, timeSource,
                SizeEstimator.defaultEstimator(), SizeEstimator.defaultEstimator());
    }

    public CacheEngine(
            CacheConfig config,
            TimeSource timeSource,
            SizeEstimator<? super K> keySizeEstimator,
            SizeEstimator<? super V> valueSizeEstimator) {
        this(config, timeSource, keySizeEstimator, valueSizeEstimator, new MetricsRegistry());
    }

    public CacheEngine(
            CacheConfig config,
            TimeSource timeSource,
            SizeEstimator<? super K> keySizeEstimator,
            SizeEstimator<? super V> valueSizeEstimator,
            MetricsRegistry metricsRegistry) {
        this.config = Objects.requireNonNull(config, "config can't be null");
        this.timeSource = Objects.requireNonNull(timeSource, "timeSource can't be null");
        this.keySizeEstimator = Objects.requireNonNull(keySizeEstimator, "keySizeEstimator can't be null");
        this.valueSizeEstimator = Objects.requireNonNull(valueSizeEstimator, "valueSizeEstimator can't be null");
        this.metricsRegistry = Objects.requireNonNull(metricsRegistry, "metricsRegistry can't be null");
        this.sweeper = new ExpirationSweeper(
                config.sweepIntervalNanos(),
                this::sweepAllTenantsOnce,
                err -> System.err.println("SurgeShield TTL sweep error: " + err));
    }

    private void nameCheck(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tenant name can't be empty");
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("CacheEngine has been closed");
        }
    }

    public void addTenant(String name, int capacity) {
        addTenant(name, capacity, config.defaultFreshTtl(), config.defaultStaleRetention());
    }

    public void addTenant(String name, int capacity, Duration freshTtl, Duration staleRetention) {
        nameCheck(name);
        if (capacity <= 0) {
            throw new IllegalArgumentException("Tenant capacity can't be non-positive");
        }
        if (capacity > config.maxEntriesPerTenant()) {
            throw new ResourceLimitException(
                    ResourceLimitException.LimitType.MAX_ENTRIES_PER_TENANT,
                    "Tenant capacity " + capacity + " exceeds maxEntriesPerTenant " + config.maxEntriesPerTenant());
        }
        config.validateFreshTtlNanos(freshTtl);
        config.validateStaleRetentionNanos(staleRetention);

        tenantLifecycleLock.lock();
        try {
            ensureOpen();
            if (tenants.containsKey(name)) {
                throw new IllegalStateException("Tenant already exists: " + name);
            }
            if (tenants.size() >= config.maxTenants()) {
                throw new ResourceLimitException(
                        ResourceLimitException.LimitType.MAX_TENANTS,
                        "Maximum tenant limit reached: " + config.maxTenants());
            }
            if (capacity > config.maxTotalEntries() - allocatedCapacity) {
                throw new ResourceLimitException(
                        ResourceLimitException.LimitType.MAX_TOTAL_ENTRIES,
                        "Requested capacity " + capacity + " exceeds remaining aggregate budget "
                                + (config.maxTotalEntries() - allocatedCapacity));
            }
            TenantCache<K, V> cache = new TenantCache<>(
                    name, metricsRegistry, capacity, freshTtl, staleRetention,
                    config, timeSource, keySizeEstimator, valueSizeEstimator);
            tenants.put(name, cache);
            allocatedCapacity += capacity;
        } finally {
            tenantLifecycleLock.unlock();
        }
    }

    public TenantCache<K, V> getTenant(String name) {
        nameCheck(name);
        return tenants.get(name);
    }

    public TenantCache<K, V> requireTenant(String name) {
        nameCheck(name);
        ensureOpen();
        TenantCache<K, V> cache = tenants.get(name);
        if (cache == null) {
            throw new UnknownTenantException(name);
        }
        return cache;
    }

    /**
     * Removes the named tenant from the registry if present, frees its capacity budget,
     * and invalidates its cache instance.
     */
    public void dropTenant(String name) {
        nameCheck(name);
        TenantCache<K, V> removed;
        tenantLifecycleLock.lock();
        try {
            removed = tenants.remove(name);
            if (removed != null) {
                allocatedCapacity -= removed.capacity();
            }
        } finally {
            tenantLifecycleLock.unlock();
        }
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

    public long allocatedCapacity() {
        tenantLifecycleLock.lock();
        try {
            return allocatedCapacity;
        } finally {
            tenantLifecycleLock.unlock();
        }
    }

    public CacheConfig config() {
        return config;
    }

    public TimeSource timeSource() {
        return timeSource;
    }

    public MetricsRegistry metricsRegistry() {
        return metricsRegistry;
    }

    public MetricsSnapshot metricsSnapshot() {
        long totalSize = 0L;
        for (TenantCache<K, V> cache : tenants.values()) {
            totalSize += cache.size();
        }
        return metricsRegistry.snapshot(tenantId -> {
            TenantCache<K, V> cache = tenants.get(tenantId);
            return cache == null ? 0 : cache.size();
        }, totalSize);
    }

    public V get(String tenantName, K key) {
        return withTenant(tenantName, cache -> cache.get(key));
    }

    public CacheEntryView<V> inspect(String tenantName, K key) {
        return withTenant(tenantName, cache -> cache.inspect(key));
    }

    public CacheEntryView<V> lookup(String tenantName, K key) {
        return withTenant(tenantName, cache -> cache.lookup(key));
    }

    public void put(String tenantName, K key, V value) {
        withTenantVoid(tenantName, cache -> cache.put(key, value));
    }

    public void put(String tenantName, K key, V value, Duration freshTtl) {
        withTenantVoid(tenantName, cache -> cache.put(key, value, freshTtl));
    }

    public void put(String tenantName, K key, V value, Duration freshTtl, Duration staleRetention) {
        withTenantVoid(tenantName, cache -> cache.put(key, value, freshTtl, staleRetention));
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

    public long beginLoad(String tenantName, K key) {
        return withTenant(tenantName, cache -> cache.beginLoad(key));
    }

    public boolean putIfLoadTokenValid(String tenantName, K key, V value, long loadToken) {
        return withTenant(tenantName, cache -> cache.putIfLoadTokenValid(key, value, loadToken));
    }

    public boolean dropIfLoadTokenValid(String tenantName, K key, long loadToken) {
        return withTenant(tenantName, cache -> cache.dropIfLoadTokenValid(key, loadToken));
    }

    public void cancelLoad(String tenantName, K key, long loadToken) {
        if (tenantName == null || tenantName.isBlank()) {
            return;
        }
        TenantCache<K, V> cache = tenants.get(tenantName);
        if (cache != null) {
            cache.cancelLoad(key, loadToken);
        }
    }

    /**
     * Executes one bounded expiration sweep across all registered tenants.
     *
     * @return total number of hard-expired entries evicted during this pass
     */
    public int sweepExpired() {
        ensureOpen();
        return sweeper.sweepOnce();
    }

    private int sweepAllTenantsOnce() {
        if (closed) {
            return 0;
        }
        int batchSize = config.sweepBatchSize();
        int totalRemoved = 0;
        for (TenantCache<K, V> cache : tenants.values()) {
            if (closed) {
                break;
            }
            totalRemoved += cache.sweepExpired(batchSize, timeSource.nanoTime());
        }
        return totalRemoved;
    }

    public boolean isClosed() {
        return closed;
    }

    boolean isSweeperTerminated() {
        return sweeper.isExecutorTerminated();
    }

    @Override
    public void close() {
        List<TenantCache<K, V>> toInvalidate;
        tenantLifecycleLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            toInvalidate = List.copyOf(tenants.values());
            tenants.clear();
            allocatedCapacity = 0L;
        } finally {
            tenantLifecycleLock.unlock();
        }
        sweeper.close();
        for (TenantCache<K, V> cache : toInvalidate) {
            cache.invalidate();
        }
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
