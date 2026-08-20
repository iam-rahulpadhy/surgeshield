package com.rahulreigns.surgeshield.demo;

/**
 * Predefined traffic-resilience demonstration scenarios exposed by the Demo API.
 */
public enum SimulationScenario {
    TRAFFIC_SURGE(
            "TRAFFIC_SURGE",
            "Traffic Surge",
            "A sudden client burst hits a mix of warm keys and cold misses. Demonstrates request coalescing, bounded origin concurrency, and token-bucket rate protection.",
            40, 800, 25, 1500, 0, 0
    ),
    HOT_KEY_STAMPEDE(
            "HOT_KEY_STAMPEDE",
            "Hot-Key Cache Stampede",
            "Dozens of concurrent users request the exact same uncached hot item simultaneously (the university results portal scenario). Conventional caching slams the backend; SurgeShield coalesces everyone behind a single upstream fetch.",
            48, 480, 40, 2000, 0, 0
    ),
    SIMULTANEOUS_EXPIRATION(
            "SIMULTANEOUS_EXPIRATION",
            "Simultaneous Cache Expiration",
            "Many popular entries expire together right as load arrives. SurgeShield serves retained stale data immediately while bounded asynchronous background refreshes update the cache.",
            36, 360, 35, 150, 0, 0
    ),
    SLOW_DOWNSTREAM(
            "SLOW_DOWNSTREAM",
            "Slow Downstream Service",
            "The origin service becomes sluggish under latency spikes. SurgeShield shields client latency with stale-while-revalidate and prevents slow backend calls from piling up.",
            40, 320, 120, 200, 0, 0
    ),
    DOWNSTREAM_OUTAGE(
            "DOWNSTREAM_OUTAGE",
            "Temporary Downstream Outage",
            "The downstream service returns HTTP 503 errors during a transient outage. SurgeShield keeps serving eligible stale entries via stale-if-error until recovery while coalescing retries.",
            24, 480, 15, 100, 600, 10
    ),
    MULTI_TENANT_CONTENTION(
            "MULTI_TENANT_CONTENTION",
            "Multi-Tenant Contention",
            "A noisy tenant floods uncached requests alongside normal tenants. Per-tenant token buckets throttle the surge tenant fast at ingress so unaffected tenants retain sub-millisecond median latency.",
            40, 1000, 25, 3000, 0, 0
    );

    private final String id;
    private final String title;
    private final String description;
    private final int defaultConcurrentClients;
    private final int defaultRequestVolume;
    private final int defaultOriginLatencyMs;
    private final int defaultCacheTtlMs;
    private final int defaultFailureDurationMs;
    private final int defaultFailureProbabilityPct;

    SimulationScenario(
            String id,
            String title,
            String description,
            int defaultConcurrentClients,
            int defaultRequestVolume,
            int defaultOriginLatencyMs,
            int defaultCacheTtlMs,
            int defaultFailureDurationMs,
            int defaultFailureProbabilityPct) {
        this.id = id;
        this.title = title;
        this.description = description;
        this.defaultConcurrentClients = defaultConcurrentClients;
        this.defaultRequestVolume = defaultRequestVolume;
        this.defaultOriginLatencyMs = defaultOriginLatencyMs;
        this.defaultCacheTtlMs = defaultCacheTtlMs;
        this.defaultFailureDurationMs = defaultFailureDurationMs;
        this.defaultFailureProbabilityPct = defaultFailureProbabilityPct;
    }

    public String id() {
        return id;
    }

    public String title() {
        return title;
    }

    public String description() {
        return description;
    }

    public int defaultConcurrentClients() {
        return defaultConcurrentClients;
    }

    public int defaultRequestVolume() {
        return defaultRequestVolume;
    }

    public int defaultOriginLatencyMs() {
        return defaultOriginLatencyMs;
    }

    public int defaultCacheTtlMs() {
        return defaultCacheTtlMs;
    }

    public int defaultFailureDurationMs() {
        return defaultFailureDurationMs;
    }

    public int defaultFailureProbabilityPct() {
        return defaultFailureProbabilityPct;
    }

    public SimulationRequest defaultRequest() {
        return new SimulationRequest(
                this,
                defaultConcurrentClients,
                defaultRequestVolume,
                defaultOriginLatencyMs,
                defaultCacheTtlMs,
                defaultFailureDurationMs,
                defaultFailureProbabilityPct);
    }

    public static SimulationScenario fromId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("scenario is required");
        }
        String normalized = raw.trim().toUpperCase().replace('-', '_');
        for (SimulationScenario scenario : values()) {
            if (scenario.id.equals(normalized)) {
                return scenario;
            }
        }
        throw new IllegalArgumentException("Unknown scenario: " + raw);
    }
}
