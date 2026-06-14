package com.rahulreigns.surgeshield;

/**
 * Thrown when an operation targets a tenant that is not registered or has been removed.
 */
public class UnknownTenantException extends IllegalStateException {
    private final String tenantName;

    public UnknownTenantException(String tenantName) {
        super("Unknown tenant: " + tenantName);
        this.tenantName = tenantName;
    }

    public UnknownTenantException(String tenantName, Throwable cause) {
        super("Unknown tenant: " + tenantName, cause);
        this.tenantName = tenantName;
    }

    public String getTenantName() {
        return tenantName;
    }
}
