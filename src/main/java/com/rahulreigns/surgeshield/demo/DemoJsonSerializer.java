package com.rahulreigns.surgeshield.demo;

import java.util.Locale;
import java.util.Map;

/**
 * Deterministic JSON formatter for Demo API responses without external serialization libraries.
 */
final class DemoJsonSerializer {

    private DemoJsonSerializer() {
    }

    static String health(int activeSimulations, int maxConcurrentSimulations, long timeoutSeconds) {
        return "{\n"
                + "  \"status\": \"UP\",\n"
                + "  \"activeSimulations\": " + activeSimulations + ",\n"
                + "  \"maxConcurrentSimulations\": " + maxConcurrentSimulations + ",\n"
                + "  \"simulationTimeoutSeconds\": " + timeoutSeconds + ",\n"
                + "  \"publicRawTcpExposed\": false\n"
                + "}\n";
    }

    static String error(String code, String message) {
        return "{\n"
                + "  \"error\": " + jsonString(code) + ",\n"
                + "  \"message\": " + jsonString(message) + "\n"
                + "}\n";
    }

    static String scenarios() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"bounds\": {\n")
                .append("    \"concurrentClients\": {\"min\": ").append(SimulationRequest.MIN_CONCURRENT_CLIENTS)
                .append(", \"max\": ").append(SimulationRequest.MAX_CONCURRENT_CLIENTS).append("},\n")
                .append("    \"requestVolume\": {\"min\": ").append(SimulationRequest.MIN_REQUEST_VOLUME)
                .append(", \"max\": ").append(SimulationRequest.MAX_REQUEST_VOLUME).append("},\n")
                .append("    \"originLatencyMs\": {\"min\": ").append(SimulationRequest.MIN_ORIGIN_LATENCY_MS)
                .append(", \"max\": ").append(SimulationRequest.MAX_ORIGIN_LATENCY_MS).append("},\n")
                .append("    \"cacheTtlMs\": {\"min\": ").append(SimulationRequest.MIN_CACHE_TTL_MS)
                .append(", \"max\": ").append(SimulationRequest.MAX_CACHE_TTL_MS).append("},\n")
                .append("    \"failureDurationMs\": {\"min\": ").append(SimulationRequest.MIN_FAILURE_DURATION_MS)
                .append(", \"max\": ").append(SimulationRequest.MAX_FAILURE_DURATION_MS).append("},\n")
                .append("    \"failureProbabilityPct\": {\"min\": ").append(SimulationRequest.MIN_FAILURE_PROBABILITY_PCT)
                .append(", \"max\": ").append(SimulationRequest.MAX_FAILURE_PROBABILITY_PCT).append("}\n")
                .append("  },\n");
        sb.append("  \"scenarios\": [\n");
        SimulationScenario[] values = SimulationScenario.values();
        for (int i = 0; i < values.length; i++) {
            SimulationScenario s = values[i];
            sb.append("    {\n")
                    .append("      \"id\": ").append(jsonString(s.id())).append(",\n")
                    .append("      \"title\": ").append(jsonString(s.title())).append(",\n")
                    .append("      \"description\": ").append(jsonString(s.description())).append(",\n")
                    .append("      \"defaults\": {\n")
                    .append("        \"concurrentClients\": ").append(s.defaultConcurrentClients()).append(",\n")
                    .append("        \"requestVolume\": ").append(s.defaultRequestVolume()).append(",\n")
                    .append("        \"originLatencyMs\": ").append(s.defaultOriginLatencyMs()).append(",\n")
                    .append("        \"cacheTtlMs\": ").append(s.defaultCacheTtlMs()).append(",\n")
                    .append("        \"failureDurationMs\": ").append(s.defaultFailureDurationMs()).append(",\n")
                    .append("        \"failureProbabilityPct\": ").append(s.defaultFailureProbabilityPct()).append("\n")
                    .append("      }\n")
                    .append("    }");
            if (i + 1 < values.length) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    static String simulationResult(SimulationResult r) {
        SimulationRequest req = r.request();
        StringBuilder sb = new StringBuilder();
        sb.append("{\n")
                .append("  \"simulationId\": ").append(jsonString(r.simulationId())).append(",\n")
                .append("  \"timestampUtc\": ").append(jsonString(r.timestampUtc())).append(",\n")
                .append("  \"prerecorded\": false,\n")
                .append("  \"backendRequestReductionPct\": ")
                .append(r.backendRequestReductionPct() == null ? "null" : fmt(r.backendRequestReductionPct())).append(",\n")
                .append("  \"totalDurationMs\": ").append(r.totalDurationMs()).append(",\n")
                .append("  \"request\": {\n")
                .append("    \"scenario\": ").append(jsonString(req.scenario().id())).append(",\n")
                .append("    \"scenarioTitle\": ").append(jsonString(req.scenario().title())).append(",\n")
                .append("    \"concurrentClients\": ").append(req.concurrentClients()).append(",\n")
                .append("    \"requestVolume\": ").append(req.requestVolume()).append(",\n")
                .append("    \"originLatencyMs\": ").append(req.originLatencyMs()).append(",\n")
                .append("    \"cacheTtlMs\": ").append(req.cacheTtlMs()).append(",\n")
                .append("    \"failureDurationMs\": ").append(req.failureDurationMs()).append(",\n")
                .append("    \"failureProbabilityPct\": ").append(req.failureProbabilityPct()).append("\n")
                .append("  },\n")
                .append("  \"conventional\": ");
        appendEngineReport(sb, r.conventional());
        sb.append(",\n  \"surgeShield\": ");
        appendEngineReport(sb, r.surgeShield());
        sb.append("\n}\n");
        return sb.toString();
    }

    private static void appendEngineReport(StringBuilder sb, SimulationResult.EngineRunReport e) {
        sb.append("{\n")
                .append("    \"mode\": ").append(jsonString(e.mode())).append(",\n")
                .append("    \"incomingRequests\": ").append(e.incomingRequests()).append(",\n")
                .append("    \"downstreamFetches\": ").append(e.downstreamFetches()).append(",\n")
                .append("    \"successfulOriginFetches\": ").append(e.successfulOriginFetches()).append(",\n")
                .append("    \"failedOriginFetches\": ").append(e.failedOriginFetches()).append(",\n")
                .append("    \"throughputOpsPerSec\": ").append(fmt(e.throughputOpsPerSec())).append(",\n")
                .append("    \"attemptedThroughputOpsPerSec\": ").append(fmt(e.attemptedThroughputOpsPerSec())).append(",\n")
                .append("    \"meanLatencyMs\": ").append(fmt(e.meanLatencyMs())).append(",\n")
                .append("    \"p50LatencyMs\": ").append(fmt(e.p50LatencyMs())).append(",\n")
                .append("    \"p95LatencyMs\": ").append(fmt(e.p95LatencyMs())).append(",\n")
                .append("    \"p99LatencyMs\": ").append(fmt(e.p99LatencyMs())).append(",\n")
                .append("    \"maxLatencyMs\": ").append(fmt(e.maxLatencyMs())).append(",\n")
                .append("    \"hitRatePct\": ").append(fmt(e.hitRatePct())).append(",\n")
                .append("    \"availabilityPct\": ").append(fmt(e.availabilityPct())).append(",\n")
                .append("    \"freshCacheHits\": ").append(e.freshCacheHits()).append(",\n")
                .append("    \"freshResponses\": ").append(e.freshResponses()).append(",\n")
                .append("    \"staleResponses\": ").append(e.staleResponses()).append(",\n")
                .append("    \"failedResponses\": ").append(e.failedResponses()).append(",\n")
                .append("    \"rejectedResponses\": ").append(e.rejectedResponses()).append(",\n")
                .append("    \"rateLimitedRequests\": ").append(e.rateLimitedRequests()).append(",\n")
                .append("    \"concurrencyRejections\": ").append(e.concurrencyRejections()).append(",\n")
                .append("    \"coalescedRequests\": ").append(e.coalescedRequests()).append(",\n")
                .append("    \"peakDownstreamConcurrency\": ").append(e.peakDownstreamConcurrency()).append(",\n")
                .append("    \"cacheSizeEntries\": ").append(e.cacheSizeEntries()).append(",\n")
                .append("    \"wallDurationMs\": ").append(e.wallDurationMs()).append(",\n")
                .append("    \"perTenant\": {");

        int idx = 0;
        for (Map.Entry<String, SimulationResult.TenantSimulationMetrics> entry : e.perTenant().entrySet()) {
            if (idx++ > 0) {
                sb.append(',');
            }
            SimulationResult.TenantSimulationMetrics tm = entry.getValue();
            sb.append("\n      ").append(jsonString(entry.getKey())).append(": {")
                    .append("\"tenantId\": ").append(jsonString(tm.tenantId())).append(", ")
                    .append("\"incomingRequests\": ").append(tm.incomingRequests()).append(", ")
                    .append("\"successfulResponses\": ").append(tm.successfulResponses()).append(", ")
                    .append("\"freshResponses\": ").append(tm.freshResponses()).append(", ")
                    .append("\"staleResponses\": ").append(tm.staleResponses()).append(", ")
                    .append("\"failedResponses\": ").append(tm.failedResponses()).append(", ")
                    .append("\"rejectedResponses\": ").append(tm.rejectedResponses()).append(", ")
                    .append("\"rateLimitedRequests\": ").append(tm.rateLimitedRequests()).append(", ")
                    .append("\"concurrencyRejections\": ").append(tm.concurrencyRejections()).append(", ")
                    .append("\"downstreamFetches\": ").append(tm.downstreamFetches()).append(", ")
                    .append("\"throughputOpsPerSec\": ").append(fmt(tm.throughputOpsPerSec())).append(", ")
                    .append("\"p50LatencyMs\": ").append(fmt(tm.p50LatencyMs())).append(", ")
                    .append("\"p95LatencyMs\": ").append(fmt(tm.p95LatencyMs())).append(", ")
                    .append("\"p99LatencyMs\": ").append(fmt(tm.p99LatencyMs()))
                    .append('}');
        }
        sb.append("\n    }\n  }");
    }

    private static String fmt(double val) {
        return String.format(Locale.ROOT, "%.3f", val);
    }

    static String jsonString(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
