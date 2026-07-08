package com.rahulreigns.surgeshield;

/**
 * Thrown when an operation would exceed a configured cache resource limit.
 */
public class ResourceLimitException extends RuntimeException {

    public enum LimitType {
        MAX_TENANTS,
        MAX_ENTRIES_PER_TENANT,
        MAX_TOTAL_ENTRIES,
        MAX_KEY_SIZE,
        MAX_VALUE_SIZE
    }

    private final LimitType limitType;

    public ResourceLimitException(LimitType limitType, String message) {
        super(message);
        this.limitType = limitType;
    }

    public LimitType getLimitType() {
        return limitType;
    }
}
