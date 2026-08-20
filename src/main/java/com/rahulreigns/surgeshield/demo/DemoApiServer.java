package com.rahulreigns.surgeshield.demo;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Controlled HTTP Demo API wrapping {@link SimulationRunner} and optionally serving the built
 * React dashboard static bundle.
 *
 * <p>All raw TCP cache servers run exclusively inside loopback simulations and are never exposed
 * directly by this HTTP server.
 */
public final class DemoApiServer implements AutoCloseable {
    private static final Set<String> ALLOWED_REQUEST_FIELDS = Set.of(
            "scenario",
            "concurrentClients",
            "requestVolume",
            "originLatencyMs",
            "cacheTtlMs",
            "failureDurationMs",
            "failureProbabilityPct"
    );

    private static final Set<String> FORBIDDEN_URL_FIELDS = Set.of(
            "originurl", "originuri", "targeturl", "upstreamurl", "upstream", "url", "uri", "host", "endpoint"
    );

    @FunctionalInterface
    interface SimulationExecutor {
        SimulationResult execute(SimulationRequest request) throws Exception;
    }

    private final DemoConfig config;
    private final SimulationExecutor simulationExecutorFn;
    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final ExecutorService simulationExecutor;
    private final Semaphore sessionSlots;
    private final AtomicInteger activeSimulations = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public DemoApiServer(DemoConfig config) throws IOException {
        this(config, new SimulationRunner()::run);
    }

    DemoApiServer(DemoConfig config, SimulationExecutor simulationExecutorFn) throws IOException {
        this.config = Objects.requireNonNull(config, "config can't be null");
        this.simulationExecutorFn = Objects.requireNonNull(simulationExecutorFn, "simulationExecutorFn can't be null");
        this.server = HttpServer.create(new InetSocketAddress(config.host(), config.port()), 128);
        this.httpExecutor = Executors.newFixedThreadPool(
                16, Thread.ofPlatform().name("demo-http-", 0).daemon(true).factory());
        this.simulationExecutor = Executors.newFixedThreadPool(
                config.maxConcurrentSimulations(),
                Thread.ofPlatform().name("demo-sim-", 0).daemon(true).factory());
        this.sessionSlots = new Semaphore(config.maxConcurrentSimulations());

        this.server.setExecutor(httpExecutor);
        this.server.createContext("/api/health", this::handleHealth);
        this.server.createContext("/api/scenarios", this::handleScenarios);
        this.server.createContext("/api/simulate", this::handleSimulate);
        this.server.createContext("/api/prerecorded", this::handlePrerecorded);
        this.server.createContext("/", this::handleRoot);
    }

    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("DemoApiServer is closed");
        }
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        try {
            addSecurityAndCorsHeaders(exchange.getResponseHeaders());
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendEmpty(exchange, 204);
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, DemoJsonSerializer.error("METHOD_NOT_ALLOWED", "Use GET /api/health"));
                return;
            }
            sendJson(exchange, 200, DemoJsonSerializer.health(
                    activeSimulations.get(),
                    config.maxConcurrentSimulations(),
                    config.simulationTimeout().toSeconds()));
        } finally {
            exchange.close();
        }
    }

    private void handleScenarios(HttpExchange exchange) throws IOException {
        try {
            addSecurityAndCorsHeaders(exchange.getResponseHeaders());
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendEmpty(exchange, 204);
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, DemoJsonSerializer.error("METHOD_NOT_ALLOWED", "Use GET /api/scenarios"));
                return;
            }
            sendJson(exchange, 200, DemoJsonSerializer.scenarios());
        } finally {
            exchange.close();
        }
    }

    private void handlePrerecorded(HttpExchange exchange) throws IOException {
        try {
            addSecurityAndCorsHeaders(exchange.getResponseHeaders());
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendEmpty(exchange, 204);
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, DemoJsonSerializer.error("METHOD_NOT_ALLOWED", "Use GET /api/prerecorded"));
                return;
            }
            Path path = config.prerecordedResultsPath();
            if (path == null || !Files.isRegularFile(path)) {
                sendJson(exchange, 404, DemoJsonSerializer.error(
                        "NOT_FOUND", "No prerecorded V7 benchmark file found on disk"));
                return;
            }
            String rawReport = Files.readString(path, StandardCharsets.UTF_8);
            String wrapped = "{\n"
                    + "  \"prerecorded\": true,\n"
                    + "  \"source\": " + DemoJsonSerializer.jsonString(path.toString()) + ",\n"
                    + "  \"report\": " + rawReport.trim() + "\n"
                    + "}\n";
            sendJson(exchange, 200, wrapped);
        } finally {
            exchange.close();
        }
    }

    private void handleSimulate(HttpExchange exchange) throws IOException {
        try {
            addSecurityAndCorsHeaders(exchange.getResponseHeaders());
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendEmpty(exchange, 204);
                return;
            }
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, DemoJsonSerializer.error("METHOD_NOT_ALLOWED", "Use POST /api/simulate"));
                return;
            }

            String body;
            try {
                body = readBoundedBody(exchange.getRequestBody(), config.maxRequestBodyBytes());
            } catch (PayloadTooLargeException e) {
                sendJson(exchange, 413, DemoJsonSerializer.error("PAYLOAD_TOO_LARGE", e.getMessage()));
                return;
            }

            SimulationRequest simRequest;
            try {
                simRequest = parseAndValidateRequest(body);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, DemoJsonSerializer.error("INVALID_REQUEST", e.getMessage()));
                return;
            }

            if (!sessionSlots.tryAcquire()) {
                sendJson(exchange, 429, DemoJsonSerializer.error(
                        "TOO_MANY_SIMULATIONS",
                        "Maximum concurrent simulations (" + config.maxConcurrentSimulations()
                                + ") already running; please retry shortly."));
                return;
            }

            activeSimulations.incrementAndGet();
            Future<SimulationResult> future = null;
            try {
                future = simulationExecutor.submit(() -> simulationExecutorFn.execute(simRequest));
                SimulationResult result = future.get(
                        config.simulationTimeout().toMillis(), TimeUnit.MILLISECONDS);
                sendJson(exchange, 200, DemoJsonSerializer.simulationResult(result));
            } catch (TimeoutException e) {
                if (future != null) {
                    future.cancel(true);
                }
                sendJson(exchange, 504, DemoJsonSerializer.error(
                        "SIMULATION_TIMEOUT",
                        "Simulation exceeded " + config.simulationTimeout().toSeconds() + "s safety budget and was aborted."));
            } catch (InterruptedException e) {
                if (future != null) {
                    future.cancel(true);
                }
                Thread.currentThread().interrupt();
                sendJson(exchange, 503, DemoJsonSerializer.error("INTERRUPTED", "Simulation interrupted during shutdown"));
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                String msg = cause != null && cause.getMessage() != null
                        ? cause.getMessage()
                        : "Simulation execution failed";
                sendJson(exchange, 500, DemoJsonSerializer.error("SIMULATION_FAILED", msg));
            } finally {
                activeSimulations.decrementAndGet();
                sessionSlots.release();
            }
        } finally {
            exchange.close();
        }
    }

    private void handleRoot(HttpExchange exchange) throws IOException {
        try {
            addSecurityAndCorsHeaders(exchange.getResponseHeaders());
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendEmpty(exchange, 204);
                return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, DemoJsonSerializer.error("METHOD_NOT_ALLOWED", "Method not allowed"));
                return;
            }

            Path staticDir = config.staticDir();
            if (staticDir == null || !Files.isDirectory(staticDir)) {
                sendJson(exchange, 404, DemoJsonSerializer.error(
                        "NOT_FOUND", "Unknown endpoint. Available API routes: /api/health, /api/scenarios, /api/simulate, /api/prerecorded"));
                return;
            }

            String requestPath = exchange.getRequestURI().getPath();
            if (requestPath == null || requestPath.equals("/") || requestPath.isBlank()) {
                requestPath = "/index.html";
            }
            Path rootNormalized = staticDir.toAbsolutePath().normalize();
            String relative = requestPath.startsWith("/") ? requestPath.substring(1) : requestPath;
            Path resolved = rootNormalized.resolve(relative).normalize();
            if (!resolved.startsWith(rootNormalized)) {
                sendJson(exchange, 403, DemoJsonSerializer.error("FORBIDDEN", "Invalid asset path"));
                return;
            }
            if (!Files.isRegularFile(resolved)) {
                // SPA fallback only for non-asset routes
                if (relative.contains(".")) {
                    sendJson(exchange, 404, DemoJsonSerializer.error("NOT_FOUND", "Static asset not found"));
                    return;
                }
                resolved = rootNormalized.resolve("index.html");
                if (!Files.isRegularFile(resolved)) {
                    sendJson(exchange, 404, DemoJsonSerializer.error("NOT_FOUND", "Dashboard bundle not found"));
                    return;
                }
            }
            byte[] content = Files.readAllBytes(resolved);
            exchange.getResponseHeaders().set("Content-Type", contentTypeFor(resolved.getFileName().toString()));
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(content);
            }
        } finally {
            exchange.close();
        }
    }

    static SimulationRequest parseAndValidateRequest(String json) {
        Map<String, Object> fields = SimpleJsonObjectParser.parseObject(json);
        for (String key : fields.keySet()) {
            if (FORBIDDEN_URL_FIELDS.contains(key.toLowerCase())) {
                throw new IllegalArgumentException(
                        "Field '" + key + "' is forbidden: arbitrary origin URLs cannot be supplied");
            }
            if (!ALLOWED_REQUEST_FIELDS.contains(key)) {
                throw new IllegalArgumentException("Unsupported field: " + key);
            }
        }

        Object scenarioObj = fields.get("scenario");
        if (!(scenarioObj instanceof String scenarioRaw)) {
            throw new IllegalArgumentException("Field 'scenario' must be a non-blank string");
        }
        SimulationScenario scenario = SimulationScenario.fromId(scenarioRaw);
        SimulationRequest defaults = scenario.defaultRequest();

        int concurrentClients = readIntField(fields, "concurrentClients", defaults.concurrentClients());
        int requestVolume = readIntField(fields, "requestVolume", defaults.requestVolume());
        int originLatencyMs = readIntField(fields, "originLatencyMs", defaults.originLatencyMs());
        int cacheTtlMs = readIntField(fields, "cacheTtlMs", defaults.cacheTtlMs());
        int failureDurationMs = readIntField(fields, "failureDurationMs", defaults.failureDurationMs());
        int failureProbabilityPct = readIntField(fields, "failureProbabilityPct", defaults.failureProbabilityPct());

        return new SimulationRequest(
                scenario,
                concurrentClients,
                requestVolume,
                originLatencyMs,
                cacheTtlMs,
                failureDurationMs,
                failureProbabilityPct);
    }

    private static int readIntField(Map<String, Object> fields, String name, int defaultValue) {
        if (!fields.containsKey(name) || fields.get(name) == null) {
            return defaultValue;
        }
        Object raw = fields.get(name);
        if (raw instanceof Long l) {
            if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(name + " out of 32-bit integer range");
            }
            return l.intValue();
        }
        throw new IllegalArgumentException("Field '" + name + "' must be an integer");
    }

    private static String readBoundedBody(InputStream in, int maxBytes) throws IOException, PayloadTooLargeException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[Math.min(1024, maxBytes)];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new PayloadTooLargeException("Request body exceeds maximum " + maxBytes + " bytes");
            }
            out.write(buf, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void addSecurityAndCorsHeaders(Headers headers) {
        headers.set("Access-Control-Allow-Origin", "*");
        headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        headers.set("Access-Control-Allow-Headers", "Content-Type");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Cache-Control", "no-store");
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }

    private static String contentTypeFor(String filename) {
        String lower = filename.toLowerCase();
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        server.stop(1);
        shutdownExecutor(simulationExecutor);
        shutdownExecutor(httpExecutor);
    }

    private static void shutdownExecutor(ExecutorService executor) {
        executor.shutdownNow();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class PayloadTooLargeException extends Exception {
        PayloadTooLargeException(String message) {
            super(message);
        }
    }
}
