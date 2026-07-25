package com.rahulreigns.surgeshield.origin;

/**
 * Retrieves missing values for a tenant and key from an authoritative downstream source.
 */
@FunctionalInterface
public interface OriginLoader {

    OriginResult load(String tenantId, String key);
}
