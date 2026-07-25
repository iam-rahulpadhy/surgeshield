package com.rahulreigns.surgeshield.config;

import java.time.Duration;

/**
 * Immutable configuration for the SurgeShield TCP server and framing limits.
 */
public final class ServerConfig {
    private static final int MIN_RESPONSE_FRAME_BYTES = 64;
    private static final ServerConfig DEFAULTS = builder().build();

    private final String host;
    private final int port;
    private final int backlog;
    private final Duration readTimeout;
    private final int maxActiveConnections;
    private final int maxRequestBytes;
    private final int maxResponseBytes;
    private final Duration shutdownGracePeriod;

    private ServerConfig(Builder builder) {
        if (builder.host == null || builder.host.isBlank()) {
            throw new IllegalArgumentException("host can't be blank");
        }
        if (builder.port < 0 || builder.port > 65_535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        if (builder.backlog <= 0) {
            throw new IllegalArgumentException("backlog must be positive");
        }
        if (builder.readTimeout == null || !builder.readTimeout.isPositive()) {
            throw new IllegalArgumentException("readTimeout must be positive");
        }
        if (builder.maxActiveConnections <= 0) {
            throw new IllegalArgumentException("maxActiveConnections must be positive");
        }
        if (builder.maxRequestBytes <= 0) {
            throw new IllegalArgumentException("maxRequestBytes must be positive");
        }
        if (builder.maxResponseBytes < MIN_RESPONSE_FRAME_BYTES) {
            throw new IllegalArgumentException(
                    "maxResponseBytes must be at least " + MIN_RESPONSE_FRAME_BYTES);
        }
        if (builder.shutdownGracePeriod == null || builder.shutdownGracePeriod.isNegative()) {
            throw new IllegalArgumentException("shutdownGracePeriod must be non-negative");
        }

        this.host = builder.host;
        this.port = builder.port;
        this.backlog = builder.backlog;
        this.readTimeout = builder.readTimeout;
        this.maxActiveConnections = builder.maxActiveConnections;
        this.maxRequestBytes = builder.maxRequestBytes;
        this.maxResponseBytes = builder.maxResponseBytes;
        this.shutdownGracePeriod = builder.shutdownGracePeriod;
    }

    public static ServerConfig defaults() {
        return DEFAULTS;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public int backlog() {
        return backlog;
    }

    public Duration readTimeout() {
        return readTimeout;
    }

    public int maxActiveConnections() {
        return maxActiveConnections;
    }

    public int maxRequestBytes() {
        return maxRequestBytes;
    }

    public int maxResponseBytes() {
        return maxResponseBytes;
    }

    public Duration shutdownGracePeriod() {
        return shutdownGracePeriod;
    }

    public static final class Builder {
        private String host = "127.0.0.1";
        private int port = 9090;
        private int backlog = 128;
        private Duration readTimeout = Duration.ofSeconds(10);
        private int maxActiveConnections = 1_024;
        private int maxRequestBytes = 64 * 1024;
        private int maxResponseBytes = 2 * 1024 * 1024;
        private Duration shutdownGracePeriod = Duration.ofSeconds(2);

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

        public Builder backlog(int backlog) {
            this.backlog = backlog;
            return this;
        }

        public Builder readTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
            return this;
        }

        public Builder maxActiveConnections(int maxActiveConnections) {
            this.maxActiveConnections = maxActiveConnections;
            return this;
        }

        public Builder maxRequestBytes(int maxRequestBytes) {
            this.maxRequestBytes = maxRequestBytes;
            return this;
        }

        public Builder maxResponseBytes(int maxResponseBytes) {
            this.maxResponseBytes = maxResponseBytes;
            return this;
        }

        public Builder shutdownGracePeriod(Duration shutdownGracePeriod) {
            this.shutdownGracePeriod = shutdownGracePeriod;
            return this;
        }

        public ServerConfig build() {
            return new ServerConfig(this);
        }
    }
}
