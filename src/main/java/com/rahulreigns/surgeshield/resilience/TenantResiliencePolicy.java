package com.rahulreigns.surgeshield.resilience;

/**
 * Per-tenant stale response policies controlling {@code stale-if-error} and
 * {@code stale-while-revalidate} independently.
 */
public record TenantResiliencePolicy(
        boolean staleIfErrorEnabled,
        boolean staleWhileRevalidateEnabled
) {

    public static TenantResiliencePolicy strict() {
        return new TenantResiliencePolicy(false, false);
    }

    public static TenantResiliencePolicy staleIfErrorOnly() {
        return new TenantResiliencePolicy(true, false);
    }

    public static TenantResiliencePolicy staleWhileRevalidateOnly() {
        return new TenantResiliencePolicy(false, true);
    }

    public static TenantResiliencePolicy full() {
        return new TenantResiliencePolicy(true, true);
    }
}
