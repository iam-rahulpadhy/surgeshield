package com.rahulreigns.surgeshield.coordination;

import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.ResourceLimitException;
import com.rahulreigns.surgeshield.UnknownTenantException;
import com.rahulreigns.surgeshield.origin.OriginLoader;
import com.rahulreigns.surgeshield.origin.OriginResult;

import java.util.Objects;

/**
 * Coordinates read-through cache lookups against {@link CacheEngine} and {@link OriginLoader}.
 *
 * <p>All downstream origin I/O executes outside cache storage locks. In V4, overlapping cache
 * misses independently invoke the origin loader (establishing the conventional baseline).
 */
public final class CacheCoordinator {
    private final CacheEngine<String, byte[]> cacheEngine;
    private final OriginLoader originLoader;

    public CacheCoordinator(CacheEngine<String, byte[]> cacheEngine, OriginLoader originLoader) {
        this.cacheEngine = Objects.requireNonNull(cacheEngine, "cacheEngine can't be null");
        this.originLoader = Objects.requireNonNull(originLoader, "originLoader can't be null");
    }

    public GetOutcome get(String tenantId, String key) {
        if (tenantId == null || tenantId.isBlank()) {
            return GetOutcome.invalidRequest("tenantId can't be blank");
        }
        if (key == null || key.isBlank()) {
            return GetOutcome.invalidRequest("key can't be blank");
        }

        byte[] cached;
        try {
            cached = cacheEngine.get(tenantId, key);
        } catch (UnknownTenantException e) {
            return GetOutcome.unknownTenant(tenantId);
        } catch (ResourceLimitException | IllegalArgumentException e) {
            return GetOutcome.invalidRequest(e.getMessage());
        } catch (IllegalStateException e) {
            return GetOutcome.internalError(e.getMessage());
        }

        if (cached != null) {
            return GetOutcome.hit(cached);
        }

        OriginResult originResult;
        try {
            originResult = originLoader.load(tenantId, key);
        } catch (RuntimeException e) {
            return GetOutcome.upstreamFailure("Origin loader failed: " + e.getMessage());
        }

        if (originResult == null) {
            return GetOutcome.upstreamFailure("Origin loader returned null");
        }

        return switch (originResult.status()) {
            case SUCCESS -> storeAndReturn(tenantId, key, originResult.value());
            case NOT_FOUND -> GetOutcome.notFound();
            case TRANSIENT_FAILURE, NON_RETRYABLE_FAILURE ->
                    GetOutcome.upstreamFailure(originResult.errorMessage());
        };
    }

    private GetOutcome storeAndReturn(String tenantId, String key, byte[] value) {
        if (value.length <= cacheEngine.config().maxValueBytes()) {
            try {
                cacheEngine.put(tenantId, key, value);
            } catch (UnknownTenantException e) {
                return GetOutcome.unknownTenant(tenantId);
            } catch (ResourceLimitException ignored) {
                // Ineligible oversized values are still returned to the caller without caching.
            } catch (IllegalStateException e) {
                return GetOutcome.internalError(e.getMessage());
            }
        }
        return GetOutcome.loaded(value);
    }

    public int registeredTenantCount() {
        return cacheEngine.tenantCount();
    }
}
