package com.rahulreigns.surgeshield.origin;

/**
 * Distinct outcomes from attempting to fetch a key from a downstream origin service.
 */
public enum OriginStatus {
    /** Downstream returned a valid, cache-eligible payload. */
    SUCCESS,
    /** Downstream confirmed the resource does not exist (e.g., HTTP 404/410). */
    NOT_FOUND,
    /** Temporary failure such as timeout, I/O error, 429, or 5xx. */
    TRANSIENT_FAILURE,
    /** Non-retryable client, configuration, or response-limit failure. */
    NON_RETRYABLE_FAILURE
}
