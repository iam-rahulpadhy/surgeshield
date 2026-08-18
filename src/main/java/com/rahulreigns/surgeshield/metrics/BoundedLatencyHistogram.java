package com.rahulreigns.surgeshield.metrics;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Fixed-memory, thread-safe log-linear latency histogram recording nanosecond durations
 * across [0, ~18 minutes] with bounded (~3.1%) quantization error and exact mean/max tracking.
 */
public final class BoundedLatencyHistogram {
    private static final int SUB_BUCKET_BITS = 4;
    private static final int SUB_BUCKETS = 1 << SUB_BUCKET_BITS; // 16
    private static final int MAX_EXPONENT = 40; // covers up to ~1.1e12 ns (~18 min)
    private static final int TOTAL_BUCKETS = (MAX_EXPONENT + 2) * SUB_BUCKETS;

    private final LongAdder[] buckets;
    private final LongAdder count = new LongAdder();
    private final LongAdder totalNanos = new LongAdder();
    private final AtomicLong maxNanos = new AtomicLong(0L);

    public BoundedLatencyHistogram() {
        this.buckets = new LongAdder[TOTAL_BUCKETS];
        for (int i = 0; i < TOTAL_BUCKETS; i++) {
            this.buckets[i] = new LongAdder();
        }
    }

    public void record(long durationNanos) {
        long clamped = Math.max(0L, durationNanos);
        count.increment();
        totalNanos.add(clamped);
        maxNanos.accumulateAndGet(clamped, Math::max);
        buckets[bucketIndex(clamped)].increment();
    }

    public LatencySnapshot snapshot() {
        long[] counts = new long[TOTAL_BUCKETS];
        long bucketSum = 0L;
        for (int i = 0; i < TOTAL_BUCKETS; i++) {
            long c = buckets[i].sum();
            counts[i] = c;
            bucketSum += c;
        }
        long recordedCount = Math.max(bucketSum, count.sum());
        long sumNanos = totalNanos.sum();
        long max = maxNanos.get();
        if (bucketSum == 0L) {
            return new LatencySnapshot(0L, 0.0, 0L, 0L, 0L, 0L);
        }
        double mean = (double) sumNanos / recordedCount;
        long p50 = Math.min(max, percentileFromBuckets(counts, bucketSum, 0.50));
        long p95 = Math.min(max, percentileFromBuckets(counts, bucketSum, 0.95));
        long p99 = Math.min(max, percentileFromBuckets(counts, bucketSum, 0.99));
        return new LatencySnapshot(recordedCount, mean, p50, p95, p99, max);
    }

    static int bucketIndex(long nanos) {
        if (nanos < SUB_BUCKETS) {
            return (int) nanos;
        }
        int highestBit = 63 - Long.numberOfLeadingZeros(nanos);
        int exp = highestBit - SUB_BUCKET_BITS;
        if (exp > MAX_EXPONENT) {
            return TOTAL_BUCKETS - 1;
        }
        int sub = (int) ((nanos >>> exp) & (SUB_BUCKETS - 1));
        return (exp + 1) * SUB_BUCKETS + sub;
    }

    static long bucketMidpointNanos(int index) {
        if (index < SUB_BUCKETS) {
            return index;
        }
        int group = (index / SUB_BUCKETS) - 1;
        int sub = index % SUB_BUCKETS;
        long low = ((long) (SUB_BUCKETS + sub)) << group;
        long step = 1L << group;
        return low + (step >>> 1);
    }

    private static long percentileFromBuckets(long[] counts, long total, double quantile) {
        long targetRank = Math.max(1L, (long) Math.ceil(quantile * total));
        long cumulative = 0L;
        for (int i = 0; i < counts.length; i++) {
            cumulative += counts[i];
            if (cumulative >= targetRank) {
                return bucketMidpointNanos(i);
            }
        }
        return bucketMidpointNanos(counts.length - 1);
    }
}
