package com.rahulreigns.surgeshield.benchmark;

import com.rahulreigns.surgeshield.CacheConfig;
import com.rahulreigns.surgeshield.CacheEngine;
import com.rahulreigns.surgeshield.TimeSource;
import com.rahulreigns.surgeshield.config.CoordinatorConfig;
import com.rahulreigns.surgeshield.coordination.CacheCoordinator;
import com.rahulreigns.surgeshield.coordination.GetOutcome;
import com.rahulreigns.surgeshield.metrics.BoundedLatencyHistogram;
import com.rahulreigns.surgeshield.origin.FakeOriginLoader;
import com.rahulreigns.surgeshield.ratelimit.RateLimitPolicy;
import com.rahulreigns.surgeshield.ratelimit.TokenBucketRateLimiter;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.results.format.ResultFormatType;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Isolated JMH microbenchmarks measuring core SurgeShield hot-path operations in pure Java
 * (excluding TCP and downstream HTTP latency).
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 700, timeUnit = TimeUnit.MILLISECONDS)
@Fork(1)
@State(Scope.Benchmark)
public class CacheMicrobenchmark {
    private static final int KEY_SPACE = 1024;
    private static final byte[] PAYLOAD = "payload-256-bytes-".repeat(14).getBytes(StandardCharsets.UTF_8);

    private String[] keys;
    private CacheEngine<String, byte[]> cacheEngine;
    private CacheCoordinator baselineCoordinator;
    private CacheCoordinator surgeShieldCoordinator;
    private TokenBucketRateLimiter rateLimiter;
    private BoundedLatencyHistogram histogram;

    @Setup(Level.Trial)
    public void setup() {
        keys = new String[KEY_SPACE];
        for (int i = 0; i < KEY_SPACE; i++) {
            keys[i] = "key-" + i;
        }

        CacheConfig cacheConfig = CacheConfig.builder()
                .sweepInterval(Duration.ZERO)
                .defaultFreshTtl(Duration.ofHours(1))
                .build();
        cacheEngine = new CacheEngine<>(cacheConfig);
        cacheEngine.addTenant("bench", KEY_SPACE * 2);
        for (String key : keys) {
            cacheEngine.put("bench", key, PAYLOAD);
        }

        FakeOriginLoader fakeOrigin = new FakeOriginLoader();
        CoordinatorConfig baselineConfig = CoordinatorConfig.builder()
                .singleflightEnabled(false)
                .downstreamConcurrencyLimitEnabled(false)
                .build();
        CoordinatorConfig fullConfig = CoordinatorConfig.builder()
                .tenantRateLimitPolicy("bench", RateLimitPolicy.of(1_000_000_000L, 1_000_000_000.0))
                .build();

        baselineCoordinator = new CacheCoordinator(cacheEngine, fakeOrigin, baselineConfig);
        surgeShieldCoordinator = new CacheCoordinator(cacheEngine, fakeOrigin, fullConfig);

        rateLimiter = new TokenBucketRateLimiter(
                RateLimitPolicy.unlimited(),
                Map.of("bench", RateLimitPolicy.of(1_000_000_000L, 1_000_000_000.0)),
                TimeSource.system());
        histogram = new BoundedLatencyHistogram();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        surgeShieldCoordinator.close();
        baselineCoordinator.close();
        cacheEngine.close();
    }

    private String randomKey() {
        return keys[ThreadLocalRandom.current().nextInt(KEY_SPACE)];
    }

    @Benchmark
    @Threads(1)
    public byte[] cacheEngineGetHit_1Thread() {
        return cacheEngine.get("bench", randomKey());
    }

    @Benchmark
    @Threads(8)
    public byte[] cacheEngineGetHit_8Threads() {
        return cacheEngine.get("bench", randomKey());
    }

    @Benchmark
    @Threads(1)
    public void cacheEnginePutOverwrite_1Thread() {
        cacheEngine.put("bench", randomKey(), PAYLOAD);
    }

    @Benchmark
    @Threads(8)
    public boolean rateLimiterTryAcquire_8Threads() {
        return rateLimiter.tryAcquire("bench");
    }

    @Benchmark
    @Threads(8)
    public void boundedHistogramRecord_8Threads() {
        histogram.record(125_000L);
    }

    @Benchmark
    @Threads(8)
    public GetOutcome coordinatorBaselineHit_8Threads() {
        return baselineCoordinator.get("bench", randomKey());
    }

    @Benchmark
    @Threads(8)
    public GetOutcome coordinatorFullSurgeShieldHit_8Threads() {
        return surgeShieldCoordinator.get("bench", randomKey());
    }

    public static void main(String[] args) throws Exception {
        Path outPath = Path.of(args.length > 0 ? args[0] : "benchmarks/results/jmh-results.json");
        Files.createDirectories(outPath.getParent());
        Options opt = new OptionsBuilder()
                .include(CacheMicrobenchmark.class.getSimpleName())
                .resultFormat(ResultFormatType.JSON)
                .result(outPath.toString())
                .build();
        new Runner(opt).run();
    }
}
