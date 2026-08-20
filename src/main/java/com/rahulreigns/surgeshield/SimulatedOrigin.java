package com.rahulreigns.surgeshield;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real loopback HTTP server, synthetic data, controlled delay and failure. */
final class SimulatedOrigin implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger requests = new AtomicInteger(), active = new AtomicInteger(), peak = new AtomicInteger();
    private final int delayMs;
    private final boolean fail;
    SimulatedOrigin(int delayMs, boolean fail) throws IOException {
        this.delayMs = delayMs; this.fail = fail;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 128);
        server.setExecutor(executor);
        server.createContext("/data/", exchange -> {
            requests.incrementAndGet(); peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try (exchange) {
                try { Thread.sleep(delayMs); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                byte[] body = (fail ? "temporarily unavailable" : "value:" + exchange.getRequestURI().getPath())
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(fail ? 503 : 200, body.length);
                exchange.getResponseBody().write(body);
            } finally { active.decrementAndGet(); }
        });
        server.start();
    }
    int port() { return server.getAddress().getPort(); }
    int requests() { return requests.get(); }
    int peak() { return peak.get(); }
    void reset() throws InterruptedException {
        long start = System.nanoTime();
        while (active.get() != 0) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(2)) throw new IllegalStateException("Origin did not become idle");
            Thread.sleep(1);
        }
        requests.set(0); peak.set(0);
    }
    @Override public void close() { server.stop(0); executor.shutdownNow(); }
}
