package com.rahulreigns.surgeshield.coordination;

import java.util.Objects;

/**
 * Outcome of a coordinated cache lookup / read-through origin fetch.
 */
public record GetOutcome(
        Status status,
        byte[] value,
        String errorMessage
) {

    public enum Status {
        HIT,
        MISS_LOADED,
        STALE_HIT,
        NOT_FOUND,
        UNKNOWN_TENANT,
        INVALID_REQUEST,
        UPSTREAM_FAILURE,
        OVERLOADED,
        RATE_LIMITED,
        INTERNAL_ERROR
    }

    public GetOutcome {
        Objects.requireNonNull(status, "status can't be null");
    }

    public static GetOutcome hit(byte[] value) {
        return new GetOutcome(Status.HIT, Objects.requireNonNull(value, "value can't be null"), null);
    }

    public static GetOutcome loaded(byte[] value) {
        return new GetOutcome(Status.MISS_LOADED, Objects.requireNonNull(value, "value can't be null"), null);
    }

    public static GetOutcome staleHit(byte[] value) {
        return new GetOutcome(Status.STALE_HIT, Objects.requireNonNull(value, "value can't be null"), null);
    }

    public static GetOutcome notFound() {
        return new GetOutcome(Status.NOT_FOUND, null, "Resource not found");
    }

    public static GetOutcome unknownTenant(String tenantId) {
        return new GetOutcome(Status.UNKNOWN_TENANT, null, "Unknown tenant: " + tenantId);
    }

    public static GetOutcome invalidRequest(String message) {
        return new GetOutcome(Status.INVALID_REQUEST, null, message);
    }

    public static GetOutcome upstreamFailure(String message) {
        return new GetOutcome(Status.UPSTREAM_FAILURE, null,
                message == null || message.isBlank() ? "Upstream request failed" : message);
    }

    public static GetOutcome overloaded(String message) {
        return new GetOutcome(Status.OVERLOADED, null,
                message == null || message.isBlank() ? "Downstream concurrency limit exceeded" : message);
    }

    public static GetOutcome rateLimited(String message) {
        return new GetOutcome(Status.RATE_LIMITED, null,
                message == null || message.isBlank() ? "Rate limit exceeded" : message);
    }

    public boolean isStale() {
        return status == Status.STALE_HIT;
    }

    public static GetOutcome internalError(String message) {
        return new GetOutcome(Status.INTERNAL_ERROR, null,
                message == null || message.isBlank() ? "Internal error" : message);
    }
}
