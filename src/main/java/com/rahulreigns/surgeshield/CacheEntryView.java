package com.rahulreigns.surgeshield;

/**
 * Immutable snapshot returned when inspecting a cache entry's lifecycle state.
 *
 * <p>For {@link EntryState#ABSENT} and {@link EntryState#HARD_EXPIRED}, {@code value} is always
 * {@code null}.
 */
public record CacheEntryView<V>(
        EntryState state,
        V value,
        long freshnessDeadlineNanos,
        long hardExpirationDeadlineNanos
) {
}
