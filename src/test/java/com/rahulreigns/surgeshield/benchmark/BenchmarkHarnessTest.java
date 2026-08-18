package com.rahulreigns.surgeshield.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BenchmarkHarnessTest {

    @Test
    @Timeout(30)
    void benchmarkHarnessSmokeRunProducesValidCsvAndJsonAndShowsStampedeReduction(@TempDir Path tempDir)
            throws Exception {
        SurgeShieldBenchmarkRunner runner =
                new SurgeShieldBenchmarkRunner(SurgeShieldBenchmarkRunner.Options.fastSmoke());
        BenchmarkModels.BenchmarkReport report = runner.runAll();

        assertFalse(report.summaries().isEmpty());

        // Verify Scenario A shows singleflight reduction vs conventional LRU
        BenchmarkModels.ScenarioSummary baselineA = report.summaries().stream()
                .filter(s -> s.scenarioId().equals("A") && s.mode() == BenchmarkConfigurationMode.CONVENTIONAL_LRU)
                .findFirst()
                .orElseThrow();
        BenchmarkModels.ScenarioSummary fullA = report.summaries().stream()
                .filter(s -> s.scenarioId().equals("A") && s.mode() == BenchmarkConfigurationMode.FULL_SURGESHIELD)
                .findFirst()
                .orElseThrow();

        assertTrue(baselineA.meanOriginFetchAttempts() > fullA.meanOriginFetchAttempts());
        assertTrue(fullA.backendRequestReductionPct() != null && fullA.backendRequestReductionPct() > 50.0);

        Path csv = tempDir.resolve("smoke.csv");
        Path json = tempDir.resolve("smoke.json");
        BenchmarkReportWriter.writeCsv(report, csv);
        BenchmarkReportWriter.writeJson(report, json);

        assertTrue(Files.size(csv) > 100);
        assertTrue(Files.size(json) > 100);
    }
}
