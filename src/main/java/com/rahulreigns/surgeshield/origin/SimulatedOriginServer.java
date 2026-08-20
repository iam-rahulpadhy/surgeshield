package com.rahulreigns.surgeshield.origin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight JDK {@link HttpServer}-based downstream origin simulator for integration testing.
 *
 * <p>Supports configurable latency, stubbed resources, missing keys (404), transient failures,
 * full outages, and exact per-key and total backend request counting.
 */
public final class SimulatedOriginServer implements AutoCloseable {

    public record ResourceKey(String tenantId, String key) {
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final ConcurrentHashMap<ResourceKey, byte[]> resources = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ResourceKey, AtomicLong> keyRequestCounts = new ConcurrentHashMap<>();
    private final AtomicLong totalRequests = new AtomicLong();
    private final AtomicInteger remainingTransientFailures = new AtomicInteger();
    private final AtomicBoolean outageActive = new AtomicBoolean(false);
    private volatile int transientFailureStatus = 503;
    private volatile int outageStatus = 503;
    private volatile long latencyMillis = 0L;
    private volatile double failureProbability = 0.0;

    public SimulatedOriginServer(int port) throws IOException {
        if (port < 0 || port > 65_535) {
            throw new IllegalArgumentException("port must be between 0 and 65535");
        }
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 1024);
        // Use daemon platform workers so origin sleep latency is scheduled independently of the JVM's virtual-thread pool.
        this.executor = Executors.newCachedThreadPool(
                Thread.ofPlatform().name("simulated-origin-", 0).daemon(true).factory());
        this.server.setExecutor(executor);
        this.server.createContext("/origin", this::handleRequest);
        this.server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + port() + "/origin");
    }

    public void setResource(String tenantId, String key, byte[] payload) {
        Objects.requireNonNull(tenantId, "tenantId can't be null");
        Objects.requireNonNull(key, "key can't be null");
        Objects.requireNonNull(payload, "payload can't be null");
        resources.put(new ResourceKey(tenantId, key), Arrays.copyOf(payload, payload.length));
    }

    public void removeResource(String tenantId, String key) {
        resources.remove(new ResourceKey(tenantId, key));
    }

    public void setLatency(Duration latency) {
        if (latency == null || latency.isNegative()) {
            throw new IllegalArgumentException("latency must be non-negative");
        }
        this.latencyMillis = latency.toMillis();
    }

    public void failNextRequests(int count, int statusCode) {
        if (count < 0) {
            throw new IllegalArgumentException("count must be non-negative");
        }
        if (statusCode < 400 || statusCode > 599) {
            throw new IllegalArgumentException("statusCode must be 4xx or 5xx");
        }
        this.transientFailureStatus = statusCode;
        this.remainingTransientFailures.set(count);
    }

    public void setOutage(boolean active) {
        outageActive.set(active);
    }

    public void setOutage(boolean active, int statusCode) {
        if (statusCode < 400 || statusCode > 599) {
            throw new IllegalArgumentException("statusCode must be 4xx or 5xx");
        }
        this.outageStatus = statusCode;
        outageActive.set(active);
    }

    public long totalRequests() {
        return totalRequests.get();
    }

    public long requestsFor(String tenantId, String key) {
        AtomicLong counter = keyRequestCounts.get(new ResourceKey(tenantId, key));
        return counter == null ? 0L : counter.get();
    }

    public void setFailureProbability(double failureProbability) {
        if (!Double.isFinite(failureProbability) || failureProbability < 0.0 || failureProbability > 1.0) {
            throw new IllegalArgumentException("failureProbability must be between 0.0 and 1.0");
        }
        this.failureProbability = failureProbability;
    }

    public void resetCounts() {
        totalRequests.set(0);
        keyRequestCounts.clear();
    }

    private void handleRequest(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Method Not Allowed");
                return;
            }

            String[] tenantAndKey = parseTenantAndKey(exchange.getRequestURI().getRawQuery());
            String tenantId = tenantAndKey[0];
            String key = tenantAndKey[1];
            if (tenantId == null || tenantId.isBlank() || key == null || key.isBlank()) {
                sendText(exchange, 400, "Missing tenant or key");
                return;
            }

            totalRequests.incrementAndGet();
            ResourceKey resourceKey = new ResourceKey(tenantId, key);
            keyRequestCounts.computeIfAbsent(resourceKey, ignored -> new AtomicLong()).incrementAndGet();

            long delay = latencyMillis;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    sendText(exchange, 503, "Interrupted");
                    return;
                }
            }

            if (outageActive.get()) {
                sendText(exchange, outageStatus, "Origin outage");
                return;
            }
            double prob = failureProbability;
            if (prob > 0.0 && ThreadLocalRandom.current().nextDouble() < prob) {
                sendText(exchange, transientFailureStatus, "Probabilistic transient failure");
                return;
            }
            if (decrementIfPositive(remainingTransientFailures)) {
                sendText(exchange, transientFailureStatus, "Temporary origin failure");
                return;
            }

            byte[] payload = resources.get(resourceKey);
            if (payload == null) {
                sendText(exchange, 404, "Not Found");
                return;
            }
            sendBytes(exchange, 200, payload);
        } finally {
            exchange.close();
        }
    }

    private static boolean decrementIfPositive(AtomicInteger counter) {
        while (true) {
            int current = counter.get();
            if (current <= 0) {
                return false;
            }
            if (counter.compareAndSet(current, current - 1)) {
                return true;
            }
        }
    }

    private static String[] parseTenantAndKey(String rawQuery) {
        String tenant = null;
        String key = null;
        if (rawQuery != null && !rawQuery.isEmpty()) {
            for (String param : rawQuery.split("&")) {
                int eq = param.indexOf('=');
                if (eq > 0) {
                    String name = URLDecoder.decode(param.substring(0, eq), StandardCharsets.UTF_8);
                    String val = URLDecoder.decode(param.substring(eq + 1), StandardCharsets.UTF_8);
                    if ("tenant".equals(name)) {
                        tenant = val;
                    } else if ("key".equals(name)) {
                        key = val;
                    }
                }
            }
        }
        return new String[]{tenant, key};
    }

    private static void sendText(HttpExchange exchange, int status, String body) throws IOException {
        sendBytes(exchange, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
