package com.rahulreigns.surgeshield;

import java.util.Locale;

/** Run the same live experiments without opening the web UI. CSV rows are individual trials. */
public final class BenchmarkMain {
    public static void main(String[] args) throws Exception {
        int clients = args.length > 0 ? Integer.parseInt(args[0]) : 48;
        int trials = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        if (trials < 1 || trials > 20 || clients < 4 || clients > 64) throw new IllegalArgumentException("Clients 4–64; trials 1–20");
        System.err.println("Java " + System.getProperty("java.version") + "; " + System.getProperty("os.name")
                + " " + System.getProperty("os.arch") + "; processors=" + Runtime.getRuntime().availableProcessors());
        System.out.println("scenario,trial,mode,protected_first,clients,requests,successful,fresh_hits,loaded,stale,rejected,failed,origin_http_requests,origin_attempts,peak_origin_operations,coalesced,success_ops_sec,p50_success_ms,p95_success_ms,p99_success_ms,client_ms,drain_ms");
        for (var scenario : Experiment.Scenario.values()) {
            Experiment.compare(scenario, clients, false); // one unreported warmup per scenario
            for (int i = 1; i <= trials; i++) {
                var result = Experiment.compare(scenario, clients, i % 2 == 0);
                row(result, i, "baseline", result.baseline()); row(result, i, "shield", result.shield());
            }
        }
    }
    private static void row(Experiment.Comparison r, int trial, String mode, Experiment.Report x) {
        System.out.printf(Locale.ROOT, "%s,%d,%s,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%.3f,%s,%s,%s,%.3f,%.3f%n",
                r.scenario(), trial, mode, r.protectedFirst(), r.clients(), x.requests(), x.successful(), x.freshHits(),
                x.loaded(), x.stale(), x.rejected(), x.failed(), x.fetches(), x.attempts(), x.peakOrigin(), x.coalesced(),
                x.throughput(), Experiment.number(x.p50()), Experiment.number(x.p95()), Experiment.number(x.p99()), x.clientMs(), x.drainMs());
    }
}
