package com.rahulreigns.surgeshield;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Run a persistent cache server or issue a GET from a separate process. Local demo origin only. */
public final class CacheServerMain {
    public static void main(String[] args) throws Exception {
        if (args.length == 4 && args[0].equals("get")) {
            try (var client = new TcpServer.Client(Integer.parseInt(args[1]))) {
                System.out.println(client.send("GET " + args[2] + " " + args[3]));
            }
            return;
        }
        if (args.length != 2 || !args[0].equals("serve")) {
            System.err.println("Usage: serve PORT | get PORT TENANT KEY"); return;
        }
        int port = Integer.parseInt(args[1]);
        long ttl = TimeUnit.SECONDS.toNanos(30);
        var policy = new CacheCoordinator.Policy(128, 4, 100, 100, ttl, ttl, true, true);
        try (var origin = new SimulatedOrigin(40, false);
             var loader = new HttpOrigin(origin.port());
             var cache = new CacheCoordinator(Map.of("normal", policy, "busy", policy), loader, true, 8, System::nanoTime);
             var server = new TcpServer(cache, port)) {
            System.out.println("TCP cache listening on 127.0.0.1:" + server.port() + " (tenants: normal, busy)");
            var stop = new CountDownLatch(1);
            // Complete resource cleanup before the JVM exits on Ctrl-C.
            Thread main = Thread.currentThread();
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stop.countDown();
                try { main.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            stop.await();
        }
    }
}
