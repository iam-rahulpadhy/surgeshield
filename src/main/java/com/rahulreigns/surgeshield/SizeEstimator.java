package com.rahulreigns.surgeshield;

import java.nio.ByteBuffer;

/**
 * Estimates the logical payload size in bytes for cache keys and values.
 *
 * <p>Used to enforce predictable admission limits rather than exact JVM heap accounting.
 */
@FunctionalInterface
public interface SizeEstimator<T> {

    long estimateBytes(T item);

    static <T> SizeEstimator<T> defaultEstimator() {
        return item -> {
            switch (item) {
                case byte[] bytes -> {
                    return bytes.length;
                }
                case ByteBuffer buffer -> {
                    return buffer.remaining();
                }
                case CharSequence chars -> {
                    return utf8ByteLength(chars);
                }
                case Long ignored -> {
                    return Long.BYTES;
                }
                case Integer ignored -> {
                    return Integer.BYTES;
                }
                case Short ignored -> {
                    return Short.BYTES;
                }
                case Byte ignored -> {
                    return Byte.BYTES;
                }
                case Double ignored -> {
                    return Double.BYTES;
                }
                case Float ignored -> {
                    return Float.BYTES;
                }
                case Character ignored -> {
                    return Character.BYTES;
                }
                default -> {
                    // Opaque objects use a minimal non-zero footprint unless callers supply a custom estimator.
                    return 16L;
                }
            }
        };
    }

    private static long utf8ByteLength(CharSequence sequence) {
        long count = 0;
        int len = sequence.length();
        for (int i = 0; i < len; i++) {
            char ch = sequence.charAt(i);
            if (ch < 0x80) {
                count += 1;
            } else if (ch < 0x800) {
                count += 2;
            } else if (Character.isSurrogate(ch)) {
                if (Character.isHighSurrogate(ch)
                        && i + 1 < len
                        && Character.isLowSurrogate(sequence.charAt(i + 1))) {
                    count += 4;
                    i++;
                } else {
                    // Java UTF-8 encoder maps unpaired surrogates to the 1-byte replacement '?'.
                    count += 1;
                }
            } else {
                count += 3;
            }
        }
        return count;
    }
}
