package com.rahulreigns.surgeshield;

/**
 * Lifecycle state of a cached entry relative to its freshness and hard-expiration deadlines.
 */
public enum EntryState {
    /** Within the freshness deadline and safe to return normally. */
    FRESH,
    /** Past freshness deadline but still within the retention window. */
    STALE,
    /** Past the hard-expiration deadline and must never be returned. */
    HARD_EXPIRED,
    /** No entry exists for the requested key. */
    ABSENT
}
