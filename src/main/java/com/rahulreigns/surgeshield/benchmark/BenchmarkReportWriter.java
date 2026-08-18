package com.rahulreigns.surgeshield.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Serializes {@link BenchmarkModels.BenchmarkReport} into deterministic CSV and JSON files.
 */
public final class BenchmarkReportWriter {

    private BenchmarkReportWriter() {
    }

    public static void writeCsv(BenchmarkModels.BenchmarkReport report, Path path) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("scenario_id,scenario_name,mode,workload_details,client_concurrency,payload_bytes,")
                .append("origin_latency_ms,trials,mean_origin_fetches,stddev_origin_fetches,")
                .append("backend_request_reduction_pct,mean_coalesced_requests,mean_peak_origin_concurrency,")
                .append("attempted_throughput_ops_s,successful_throughput_ops_s,stddev_successful_throughput,")
                .append("availability_pct,error_rate_pct,rejection_rate_pct,mean_stale_responses,")
                .append("mean_failed_responses,mean_rate_limited,mean_concurrency_rejected,")
                .append("mean_latency_ms,p50_latency_ms,p95_latency_ms,p99_latency_ms,")
                .append("min_p99_ms,max_p99_ms,stddev_p99_ms,max_latency_ms,")
                .append("success_p99_ms,rejection_p99_ms\n");

        for (BenchmarkModels.ScenarioSummary s : report.summaries()) {
            sb.append(csvEscape(s.scenarioId())).append(',')
                    .append(csvEscape(s.scenarioName())).append(',')
                    .append(csvEscape(s.mode().displayName())).append(',')
                    .append(csvEscape(s.workloadDetails())).append(',')
                    .append(s.clientConcurrency()).append(',')
                    .append(s.payloadBytes()).append(',')
                    .append(s.originLatencyMs()).append(',')
                    .append(s.measuredTrials()).append(',')
                    .append(fmt(s.meanOriginFetchAttempts())).append(',')
                    .append(fmt(s.stddevOriginFetchAttempts())).append(',')
                    .append(s.backendRequestReductionPct() == null ? "" : fmt(s.backendRequestReductionPct())).append(',')
                    .append(fmt(s.meanCoalescedRequests())).append(',')
                    .append(fmt(s.meanPeakOriginConcurrency())).append(',')
                    .append(fmt(s.meanAttemptedThroughputOpsPerSec())).append(',')
                    .append(fmt(s.meanSuccessfulThroughputOpsPerSec())).append(',')
                    .append(fmt(s.stddevSuccessfulThroughputOpsPerSec())).append(',')
                    .append(fmt(s.meanAvailabilityRate() * 100.0)).append(',')
                    .append(fmt(s.meanErrorRate() * 100.0)).append(',')
                    .append(fmt(s.meanRejectionRate() * 100.0)).append(',')
                    .append(fmt(s.meanStaleResponses())).append(',')
                    .append(fmt(s.meanFailedResponses())).append(',')
                    .append(fmt(s.meanRateLimitedRequests())).append(',')
                    .append(fmt(s.meanConcurrencyRejections())).append(',')
                    .append(fmt(s.meanLatencyMs())).append(',')
                    .append(fmt(s.meanP50LatencyMs())).append(',')
                    .append(fmt(s.meanP95LatencyMs())).append(',')
                    .append(fmt(s.meanP99LatencyMs())).append(',')
                    .append(fmt(s.minP99LatencyMs())).append(',')
                    .append(fmt(s.maxP99LatencyMs())).append(',')
                    .append(fmt(s.stddevP99LatencyMs())).append(',')
                    .append(fmt(s.meanMaxLatencyMs())).append(',')
                    .append(fmt(s.meanSuccessP99LatencyMs())).append(',')
                    .append(fmt(s.meanRejectionP99LatencyMs())).append('\n');
        }
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    public static void writeJson(BenchmarkModels.BenchmarkReport report, Path path) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        appendEnvironment(sb, report.environment());
        sb.append(",\n  \"summaries\": [\n");
        List<BenchmarkModels.ScenarioSummary> list = report.summaries();
        for (int i = 0; i < list.size(); i++) {
            appendSummary(sb, list.get(i));
            if (i + 1 < list.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append("  ]\n}\n");
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static void appendEnvironment(StringBuilder sb, BenchmarkModels.EnvironmentMetadata env) {
        sb.append("  \"environment\": {\n")
                .append("    \"timestampUtc\": ").append(jsonString(env.timestampUtc())).append(",\n")
                .append("    \"osName\": ").append(jsonString(env.osName())).append(",\n")
                .append("    \"osArch\": ").append(jsonString(env.osArch())).append(",\n")
                .append("    \"availableProcessors\": ").append(env.availableProcessors()).append(",\n")
                .append("    \"javaVersion\": ").append(jsonString(env.javaVersion())).append(",\n")
                .append("    \"jvmName\": ").append(jsonString(env.jvmName())).append(",\n")
                .append("    \"maxHeapBytes\": ").append(env.maxHeapBytes()).append(",\n")
                .append("    \"loadModelNotes\": ").append(jsonString(env.loadModelNotes())).append("\n")
                .append("  }");
    }

    private static void appendSummary(StringBuilder sb, BenchmarkModels.ScenarioSummary s) {
        sb.append("    {\n")
                .append("      \"scenarioId\": ").append(jsonString(s.scenarioId())).append(",\n")
                .append("      \"scenarioName\": ").append(jsonString(s.scenarioName())).append(",\n")
                .append("      \"mode\": ").append(jsonString(s.mode().displayName())).append(",\n")
                .append("      \"workloadDetails\": ").append(jsonString(s.workloadDetails())).append(",\n")
                .append("      \"clientConcurrency\": ").append(s.clientConcurrency()).append(",\n")
                .append("      \"payloadBytes\": ").append(s.payloadBytes()).append(",\n")
                .append("      \"originLatencyMs\": ").append(s.originLatencyMs()).append(",\n")
                .append("      \"measuredTrials\": ").append(s.measuredTrials()).append(",\n")
                .append("      \"meanOriginFetchAttempts\": ").append(fmt(s.meanOriginFetchAttempts())).append(",\n")
                .append("      \"stddevOriginFetchAttempts\": ").append(fmt(s.stddevOriginFetchAttempts())).append(",\n")
                .append("      \"backendRequestReductionPct\": ")
                .append(s.backendRequestReductionPct() == null ? "null" : fmt(s.backendRequestReductionPct())).append(",\n")
                .append("      \"meanCoalescedRequests\": ").append(fmt(s.meanCoalescedRequests())).append(",\n")
                .append("      \"meanPeakOriginConcurrency\": ").append(fmt(s.meanPeakOriginConcurrency())).append(",\n")
                .append("      \"meanAttemptedThroughputOpsPerSec\": ").append(fmt(s.meanAttemptedThroughputOpsPerSec())).append(",\n")
                .append("      \"meanSuccessfulThroughputOpsPerSec\": ").append(fmt(s.meanSuccessfulThroughputOpsPerSec())).append(",\n")
                .append("      \"stddevSuccessfulThroughputOpsPerSec\": ").append(fmt(s.stddevSuccessfulThroughputOpsPerSec())).append(",\n")
                .append("      \"meanAvailabilityRate\": ").append(fmt(s.meanAvailabilityRate())).append(",\n")
                .append("      \"meanErrorRate\": ").append(fmt(s.meanErrorRate())).append(",\n")
                .append("      \"meanRejectionRate\": ").append(fmt(s.meanRejectionRate())).append(",\n")
                .append("      \"meanStaleResponses\": ").append(fmt(s.meanStaleResponses())).append(",\n")
                .append("      \"meanFailedResponses\": ").append(fmt(s.meanFailedResponses())).append(",\n")
                .append("      \"meanRateLimitedRequests\": ").append(fmt(s.meanRateLimitedRequests())).append(",\n")
                .append("      \"meanConcurrencyRejections\": ").append(fmt(s.meanConcurrencyRejections())).append(",\n")
                .append("      \"meanLatencyMs\": ").append(fmt(s.meanLatencyMs())).append(",\n")
                .append("      \"meanP50LatencyMs\": ").append(fmt(s.meanP50LatencyMs())).append(",\n")
                .append("      \"meanP95LatencyMs\": ").append(fmt(s.meanP95LatencyMs())).append(",\n")
                .append("      \"meanP99LatencyMs\": ").append(fmt(s.meanP99LatencyMs())).append(",\n")
                .append("      \"minP99LatencyMs\": ").append(fmt(s.minP99LatencyMs())).append(",\n")
                .append("      \"maxP99LatencyMs\": ").append(fmt(s.maxP99LatencyMs())).append(",\n")
                .append("      \"stddevP99LatencyMs\": ").append(fmt(s.stddevP99LatencyMs())).append(",\n")
                .append("      \"meanMaxLatencyMs\": ").append(fmt(s.meanMaxLatencyMs())).append(",\n")
                .append("      \"meanSuccessP99LatencyMs\": ").append(fmt(s.meanSuccessP99LatencyMs())).append(",\n")
                .append("      \"meanRejectionP99LatencyMs\": ").append(fmt(s.meanRejectionP99LatencyMs())).append(",\n")
                .append("      \"perTenant\": ");
        appendPerTenantMap(sb, s.representativePerTenant());
        sb.append("\n    }");
    }

    private static void appendPerTenantMap(StringBuilder sb, Map<String, BenchmarkModels.TenantBreakdown> map) {
        sb.append('{');
        int idx = 0;
        for (Map.Entry<String, BenchmarkModels.TenantBreakdown> entry : map.entrySet()) {
            if (idx++ > 0) sb.append(',');
            BenchmarkModels.TenantBreakdown t = entry.getValue();
            sb.append("\n        ").append(jsonString(entry.getKey())).append(": {")
                    .append("\"totalRequests\": ").append(t.totalRequests()).append(", ")
                    .append("\"successfulResponses\": ").append(t.successfulResponses()).append(", ")
                    .append("\"rateLimitedRequests\": ").append(t.rateLimitedRequests()).append(", ")
                    .append("\"concurrencyRejections\": ").append(t.concurrencyRejections()).append(", ")
                    .append("\"failedResponses\": ").append(t.failedResponses()).append(", ")
                    .append("\"attemptedThroughputOpsPerSec\": ").append(fmt(t.attemptedThroughputOpsPerSec())).append(", ")
                    .append("\"successfulThroughputOpsPerSec\": ").append(fmt(t.successfulThroughputOpsPerSec())).append(", ")
                    .append("\"meanLatencyMs\": ").append(fmt(t.meanLatencyMs())).append(", ")
                    .append("\"p50LatencyMs\": ").append(fmt(t.p50LatencyMs())).append(", ")
                    .append("\"p95LatencyMs\": ").append(fmt(t.p95LatencyMs())).append(", ")
                    .append("\"p99LatencyMs\": ").append(fmt(t.p99LatencyMs())).append(", ")
                    .append("\"maxLatencyMs\": ").append(fmt(t.maxLatencyMs()))
                    .append('}');
        }
        if (!map.isEmpty()) {
            sb.append("\n      ");
        }
        sb.append('}');
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    private static String csvEscape(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }

    private static String jsonString(String s) {
        if (s == null) return "null";
        StringBuilder out = new StringBuilder(s.length() + 2);
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        out.append('"');
        return out.toString();
    }
}
