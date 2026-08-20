package com.rahulreigns.surgeshield;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Small browser-facing HTTP API. The TCP and origin servers are private to each experiment. */
public final class Main {
    public static void main(String[] args) throws IOException {
        int port = Integer.parseInt(System.getenv().getOrDefault("DEMO_PORT", "8080"));
        String host = System.getenv().getOrDefault("DEMO_HOST", "127.0.0.1");
        HttpServer http = HttpServer.create(new InetSocketAddress(host, port), 32);
        var pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
        http.setExecutor(pool);
        var slot = new Semaphore(1);
        var runCount = new AtomicInteger();
        http.createContext("/api/health", e -> {
            try (e) { send(e, 200, "application/json", "{\"status\":\"ok\"}"); }
        });
        http.createContext("/api/simulate", e -> {
            try (e) {
                if (!e.getRequestMethod().equals("POST")) { send(e, 405, "text/plain", "Use POST"); return; }
                // Same-origin browser calls only; no user-controlled upstream destination or request body.
                if (!"1".equals(e.getRequestHeaders().getFirst("X-SurgeShield-Demo"))) {
                    send(e, 400, "text/plain", "Missing demo header"); return;
                }
                String length = e.getRequestHeaders().getFirst("Content-Length");
                if ((length != null && !length.equals("0")) || e.getRequestHeaders().containsKey("Transfer-Encoding")) {
                    send(e, 400, "text/plain", "This endpoint does not accept a request body"); return;
                }
                String query = e.getRequestURI().getRawQuery();
                if (query == null || !query.matches("scenario=[A-Z]+&clients=[0-9]{1,2}")) {
                    send(e, 400, "text/plain", "Invalid simulation parameters"); return;
                }
                var parts = query.split("&");
                Experiment.Scenario scenario;
                int clients;
                try {
                    scenario = Experiment.Scenario.valueOf(parts[0].substring(9));
                    clients = Integer.parseInt(parts[1].substring(8));
                    if (clients < 4 || clients > 64) throw new IllegalArgumentException();
                } catch (IllegalArgumentException ex) { send(e, 400, "text/plain", "Invalid scenario or client count"); return; }
                if (!slot.tryAcquire()) { send(e, 429, "text/plain", "A simulation is running. Try again after it finishes."); return; }
                String result;
                try { result = Experiment.compare(scenario, clients, runCount.getAndIncrement() % 2 == 1).json(); }
                catch (Exception ex) {
                    System.err.println("Simulation failed: " + ex);
                    if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                    send(e, 500, "text/plain", "Simulation failed; see server logs."); return;
                } finally { slot.release(); }
                send(e, 200, "application/json", result);
            }
        });
        Map<String, String> assets = Map.of("/", "index.html", "/style.css", "style.css", "/app.js", "app.js");
        http.createContext("/", e -> {
            try (e) {
                String name = assets.get(e.getRequestURI().getPath());
                if (name == null || !e.getRequestMethod().equals("GET")) { send(e, 404, "text/plain", "Not found"); return; }
                try (var in = Main.class.getResourceAsStream("/web/" + name)) {
                    if (in == null) { send(e, 404, "text/plain", "Asset missing"); return; }
                    String type = name.endsWith(".html") ? "text/html" : name.endsWith(".css") ? "text/css" : "text/javascript";
                    send(e, 200, type, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { http.stop(1); pool.shutdownNow(); }));
        http.start();
        System.out.println("SurgeShield demo listening on http://" + host + ":" + http.getAddress().getPort());
    }
    private static void send(HttpExchange e, int code, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        e.getResponseHeaders().set("Cache-Control", "no-store");
        e.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        e.getResponseHeaders().set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'");
        e.sendResponseHeaders(code, bytes.length); e.getResponseBody().write(bytes);
    }
}
