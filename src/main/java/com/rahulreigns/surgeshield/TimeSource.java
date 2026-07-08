package com.rahulreigns.surgeshield;

/**
 * Monotonic elapsed-time source for TTL and retention calculations.
 *
 * <p>Implementations must return nanosecond readings that only ever advance or remain equal;
 * callers compare elapsed deltas rather than wall-clock timestamps.
 */
@FunctionalInterface
public interface TimeSource {

    long nanoTime();

    static TimeSource system() {
        return System::nanoTime;
    }
}
