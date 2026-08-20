package com.rahulreigns.surgeshield.demo;

import java.util.concurrent.CountDownLatch;

/**
 * Standalone entry point starting the SurgeShield controlled Demo HTTP API server and
 * registering a graceful JVM shutdown hook.
 */
public final class DemoMain {

    private DemoMain() {
    }

    public static void main(String[] args) throws Exception {
        DemoConfig config = DemoConfig.fromEnvironment();
        DemoApiServer apiServer = new DemoApiServer(config);
        CountDownLatch shutdownLatch = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("demo-shutdown-hook").unstarted(() -> {
            apiServer.close();
            shutdownLatch.countDown();
        }));

        apiServer.start();
        System.out.printf("SurgeShield Demo API listening on http://%s:%d (maxConcurrentRuns=%d, timeout=%ds)%n",
                config.host(),
                apiServer.port(),
                config.maxConcurrentSimulations(),
                config.simulationTimeout().toSeconds());
        shutdownLatch.await();
    }
}
