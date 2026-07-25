package com.rahulreigns.surgeshield.origin;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

/**
 * Deterministic, thread-safe {@link OriginLoader} for unit and concurrency testing.
 */
public final class FakeOriginLoader implements OriginLoader {

    public record TenantKey(String tenantId, String key) {
    }

    private final ConcurrentHashMap<TenantKey, OriginResult> staticResponses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<TenantKey, AtomicLong> keyRequestCounts = new ConcurrentHashMap<>();
    private final AtomicLong totalRequests = new AtomicLong();
    private volatile BiFunction<String, String, OriginResult> dynamicHandler;

    public FakeOriginLoader stubSuccess(String tenantId, String key, byte[] value) {
        Objects.requireNonNull(value, "value can't be null");
        staticResponses.put(new TenantKey(tenantId, key),
                OriginResult.success(Arrays.copyOf(value, value.length)));
        return this;
    }

    public FakeOriginLoader stubNotFound(String tenantId, String key) {
        staticResponses.put(new TenantKey(tenantId, key), OriginResult.notFound());
        return this;
    }

    public FakeOriginLoader stubTransientFailure(String tenantId, String key, int statusCode, String message) {
        staticResponses.put(new TenantKey(tenantId, key),
                OriginResult.transientFailure(statusCode, message));
        return this;
    }

    public FakeOriginLoader stubNonRetryableFailure(String tenantId, String key, int statusCode, String message) {
        staticResponses.put(new TenantKey(tenantId, key),
                OriginResult.nonRetryableFailure(statusCode, message));
        return this;
    }

    public FakeOriginLoader setDynamicHandler(BiFunction<String, String, OriginResult> handler) {
        this.dynamicHandler = handler;
        return this;
    }

    @Override
    public OriginResult load(String tenantId, String key) {
        totalRequests.incrementAndGet();
        TenantKey tk = new TenantKey(tenantId, key);
        keyRequestCounts.computeIfAbsent(tk, ignored -> new AtomicLong()).incrementAndGet();

        BiFunction<String, String, OriginResult> handler = dynamicHandler;
        if (handler != null) {
            OriginResult dynamicResult = handler.apply(tenantId, key);
            if (dynamicResult != null) {
                return dynamicResult;
            }
        }
        OriginResult configured = staticResponses.get(tk);
        if (configured == null) {
            return OriginResult.notFound();
        }
        if (configured.isSuccess()) {
            byte[] copy = Arrays.copyOf(configured.value(), configured.value().length);
            return OriginResult.success(copy);
        }
        return configured;
    }

    public long totalRequests() {
        return totalRequests.get();
    }

    public long requestsFor(String tenantId, String key) {
        AtomicLong count = keyRequestCounts.get(new TenantKey(tenantId, key));
        return count == null ? 0L : count.get();
    }

    public void resetCounts() {
        totalRequests.set(0);
        keyRequestCounts.clear();
    }
}
