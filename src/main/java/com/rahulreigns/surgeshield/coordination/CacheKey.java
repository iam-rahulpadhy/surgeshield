package com.rahulreigns.surgeshield.coordination;

import java.util.Objects;

/**
 * Uniquely identifies a tenant-scoped cache entry for process-local singleflight coordination.
 */
public record CacheKey(String tenantId, String key) {

    public CacheKey {
        Objects.requireNonNull(tenantId, "tenantId can't be null");
        Objects.requireNonNull(key, "key can't be null");
    }
}
