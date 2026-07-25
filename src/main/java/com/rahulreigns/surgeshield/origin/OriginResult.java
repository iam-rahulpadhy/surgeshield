package com.rahulreigns.surgeshield.origin;

import java.util.Objects;

/**
 * Immutable result of a downstream origin lookup.
 */
public record OriginResult(
        OriginStatus status,
        byte[] value,
        int statusCode,
        String errorMessage
) {

    public OriginResult {
        Objects.requireNonNull(status, "status can't be null");
        if (status == OriginStatus.SUCCESS && value == null) {
            throw new IllegalArgumentException("Successful OriginResult requires non-null value");
        }
        if (status != OriginStatus.SUCCESS && value != null) {
            throw new IllegalArgumentException("Non-success OriginResult must not carry a value");
        }
    }

    public static OriginResult success(byte[] value) {
        return new OriginResult(OriginStatus.SUCCESS, value, 200, null);
    }

    public static OriginResult notFound() {
        return new OriginResult(OriginStatus.NOT_FOUND, null, 404, "Resource not found");
    }

    public static OriginResult transientFailure(int statusCode, String message) {
        return new OriginResult(
                OriginStatus.TRANSIENT_FAILURE,
                null,
                statusCode,
                message == null || message.isBlank() ? "Transient origin failure" : message);
    }

    public static OriginResult nonRetryableFailure(int statusCode, String message) {
        return new OriginResult(
                OriginStatus.NON_RETRYABLE_FAILURE,
                null,
                statusCode,
                message == null || message.isBlank() ? "Non-retryable origin failure" : message);
    }

    public boolean isSuccess() {
        return status == OriginStatus.SUCCESS;
    }

    public boolean isNotFound() {
        return status == OriginStatus.NOT_FOUND;
    }

    public boolean isTransientFailure() {
        return status == OriginStatus.TRANSIENT_FAILURE;
    }
}
