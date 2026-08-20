package com.rahulreigns.surgeshield.demo;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Immutable runtime configuration for {@link DemoApiServer}, populated from builder defaults
 * or environment variables for containerized deployment.
 */
public final class DemoConfig {
    private final String host;
    private final int port;
    private final int maxConcurrentSimulations;
    private final Duration simulationTimeout;
    private final int maxRequestBodyBytes;
    private final Path staticDir;
    private final Path prerecordedResultsPath;

    private DemoConfig(Builder builder) {
        if (builder.host == null || builder.host.isBlank()) {
            throw new IllegalArgumentException("host can't be blank");
        }
        if (builder.port < 0 || builder.port > 65_535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        if (builder.maxConcurrentSimulations < 1 || builder.maxConcurrentSimulations > 16) {
            throw new IllegalArgumentException("maxConcurrentSimulations must be between 1 and 16");
        }
        if (builder.simulationTimeout == null || builder.simulationTimeout.toSeconds() < 1
                || builder.simulationTimeout.toSeconds() > 60) {
            throw new IllegalArgumentException("simulationTimeout must be between 1s and 60s");
        }
        if (builder.maxRequestBodyBytes < 256 || builder.maxRequestBodyBytes > 65_536) {
            throw new IllegalArgumentException("maxRequestBodyBytes must be between 256 and 65536");
        }
        this.host = builder.host;
        this.port = builder.port;
        this.maxConcurrentSimulations = builder.maxConcurrentSimulations;
        this.simulationTimeout = builder.simulationTimeout;
        this.maxRequestBodyBytes = builder.maxRequestBodyBytes;
        this.staticDir = builder.staticDir;
        this.prerecordedResultsPath = builder.prerecordedResultsPath;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static DemoConfig fromEnvironment() {
        return fromEnvironment(System.getenv());
    }

    public static DemoConfig fromEnvironment(Map<String, String> env) {
        Builder b = builder();
        if (env.containsKey("DEMO_HOST") && !env.get("DEMO_HOST").isBlank()) {
            b.host(env.get("DEMO_HOST").trim());
        }
        if (env.containsKey("DEMO_PORT") && !env.get("DEMO_PORT").isBlank()) {
            b.port(Integer.parseInt(env.get("DEMO_PORT").trim()));
        }
        if (env.containsKey("DEMO_MAX_CONCURRENT_RUNS") && !env.get("DEMO_MAX_CONCURRENT_RUNS").isBlank()) {
            b.maxConcurrentSimulations(Integer.parseInt(env.get("DEMO_MAX_CONCURRENT_RUNS").trim()));
        }
        if (env.containsKey("DEMO_RUN_TIMEOUT_SECONDS") && !env.get("DEMO_RUN_TIMEOUT_SECONDS").isBlank()) {
            b.simulationTimeout(Duration.ofSeconds(Integer.parseInt(env.get("DEMO_RUN_TIMEOUT_SECONDS").trim())));
        }
        if (env.containsKey("DEMO_STATIC_DIR") && !env.get("DEMO_STATIC_DIR").isBlank()) {
            b.staticDir(Path.of(env.get("DEMO_STATIC_DIR").trim()));
        }
        if (env.containsKey("DEMO_PRERECORDED_PATH") && !env.get("DEMO_PRERECORDED_PATH").isBlank()) {
            b.prerecordedResultsPath(Path.of(env.get("DEMO_PRERECORDED_PATH").trim()));
        }
        return b.build();
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public int maxConcurrentSimulations() {
        return maxConcurrentSimulations;
    }

    public Duration simulationTimeout() {
        return simulationTimeout;
    }

    public int maxRequestBodyBytes() {
        return maxRequestBodyBytes;
    }

    public Path staticDir() {
        return staticDir;
    }

    public Path prerecordedResultsPath() {
        return prerecordedResultsPath;
    }

    public static final class Builder {
        private String host = "127.0.0.1";
        private int port = 8080;
        private int maxConcurrentSimulations = 2;
        private Duration simulationTimeout = Duration.ofSeconds(15);
        private int maxRequestBodyBytes = 4_096;
        private Path staticDir = Path.of("frontend", "dist");
        private Path prerecordedResultsPath = Path.of("benchmarks", "results", "benchmark-results.json");

        private Builder() {
        }

        public Builder host(String host) {
            this.host = host;
            return this;
        }

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder maxConcurrentSimulations(int maxConcurrentSimulations) {
            this.maxConcurrentSimulations = maxConcurrentSimulations;
            return this;
        }

        public Builder simulationTimeout(Duration simulationTimeout) {
            this.simulationTimeout = simulationTimeout;
            return this;
        }

        public Builder maxRequestBodyBytes(int maxRequestBodyBytes) {
            this.maxRequestBodyBytes = maxRequestBodyBytes;
            return this;
        }

        public Builder staticDir(Path staticDir) {
            this.staticDir = staticDir;
            return this;
        }

        public Builder prerecordedResultsPath(Path prerecordedResultsPath) {
            this.prerecordedResultsPath = prerecordedResultsPath;
            return this;
        }

        public DemoConfig build() {
            return new DemoConfig(this);
        }
    }
}
