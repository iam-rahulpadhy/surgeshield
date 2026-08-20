import React, { useMemo, useState } from 'react';
import ChartPanel from './ChartPanel.jsx';

function fmtNum(n, digits = 0) {
  if (n === null || n === undefined || Number.isNaN(n)) return '—';
  return Number(n).toLocaleString(undefined, {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits
  });
}

/**
 * Technical Benchmarks view containing detailed charts, matrices, per-tenant stats,
 * and clearly labeled Prerecorded V7 reference measurements.
 */
export default function BenchmarksPage({ liveResult, prerecorded, prerecordedError, onBackToDemo }) {
  const [subTab, setSubTab] = useState(liveResult ? 'live' : 'prerecorded');

  return (
    <div className="page-container">
      <div className="page-header">
        <div>
          <span className="eyebrow">Observability &amp; Verification</span>
          <h2>Technical Benchmarks</h2>
          <p className="page-lead">
            Detailed telemetry from your active TCP loopback runs alongside reproducible multi-trial V7 benchmarks.
          </p>
        </div>
        <div className="segmented-tabs">
          <button
            type="button"
            className={`seg-btn ${subTab === 'live' ? 'active' : ''}`}
            onClick={() => setSubTab('live')}
          >
            Latest Live Simulation
          </button>
          <button
            type="button"
            className={`seg-btn ${subTab === 'prerecorded' ? 'active' : ''}`}
            onClick={() => setSubTab('prerecorded')}
          >
            Prerecorded V7 Suite
          </button>
        </div>
      </div>

      {subTab === 'live' ? (
        liveResult ? (
          <LiveDetailedBreakdown result={liveResult} />
        ) : (
          <div className="empty-panel">
            <h3>No live simulation recorded yet</h3>
            <p>Run a scenario on the Demo page to populate detailed latency, throughput, and per-tenant metrics here.</p>
            <button type="button" className="primary-btn" onClick={onBackToDemo}>
              Go to Interactive Demo
            </button>
          </div>
        )
      ) : (
        <PrerecordedSuiteView payload={prerecorded} error={prerecordedError} />
      )}
    </div>
  );
}

function LiveDetailedBreakdown({ result }) {
  const { conventional: c, surgeShield: s, request } = result;

  const backendChart = useMemo(() => ({
    labels: ['Origin Fetches', 'Coalesced Waits', 'Peak Concurrency'],
    datasets: [
      {
        label: 'Conventional LRU',
        data: [c.downstreamFetches, c.coalescedRequests, c.peakDownstreamConcurrency],
        backgroundColor: '#f59e0b'
      },
      {
        label: 'Full SurgeShield',
        data: [s.downstreamFetches, s.coalescedRequests, s.peakDownstreamConcurrency],
        backgroundColor: '#059669'
      }
    ]
  }), [c, s]);

  const latencyChart = useMemo(() => ({
    labels: ['Mean', 'P50', 'P95', 'P99', 'Max'],
    datasets: [
      {
        label: 'Conventional LRU (ms)',
        data: [c.meanLatencyMs, c.p50LatencyMs, c.p95LatencyMs, c.p99LatencyMs, c.maxLatencyMs],
        backgroundColor: '#ef4444'
      },
      {
        label: 'Full SurgeShield (ms)',
        data: [s.meanLatencyMs, s.p50LatencyMs, s.p95LatencyMs, s.p99LatencyMs, s.maxLatencyMs],
        backgroundColor: '#0284c7'
      }
    ]
  }), [c, s]);

  const throughputChart = useMemo(() => ({
    labels: ['Successful Throughput (ops/s)', 'Attempted Throughput (ops/s)'],
    datasets: [
      {
        label: 'Conventional LRU',
        data: [c.throughputOpsPerSec, c.attemptedThroughputOpsPerSec],
        backgroundColor: '#f59e0b'
      },
      {
        label: 'Full SurgeShield',
        data: [s.throughputOpsPerSec, s.attemptedThroughputOpsPerSec],
        backgroundColor: '#059669'
      }
    ]
  }), [c, s]);

  const outcomesChart = useMemo(() => ({
    labels: ['Fresh OK', 'Stale OK', 'Rejected (RL/OL)', 'Failed (Error)'],
    datasets: [
      {
        label: 'Conventional LRU',
        data: [c.freshResponses, c.staleResponses, c.rejectedResponses, c.failedResponses],
        backgroundColor: '#f59e0b'
      },
      {
        label: 'Full SurgeShield',
        data: [s.freshResponses, s.staleResponses, s.rejectedResponses, s.failedResponses],
        backgroundColor: '#059669'
      }
    ]
  }), [c, s]);

  const tenantRows = useMemo(() => {
    const ids = Array.from(new Set([
      ...Object.keys(c.perTenant || {}),
      ...Object.keys(s.perTenant || {})
    ]));
    return ids.map((id) => ({ id, conv: c.perTenant?.[id], ss: s.perTenant?.[id] }));
  }, [c.perTenant, s.perTenant]);

  const tenantChart = useMemo(() => ({
    labels: tenantRows.map((r) => r.id),
    datasets: [
      {
        label: 'Conventional ops/s',
        data: tenantRows.map((r) => r.conv?.throughputOpsPerSec || 0),
        backgroundColor: '#f59e0b'
      },
      {
        label: 'SurgeShield ops/s',
        data: tenantRows.map((r) => r.ss?.throughputOpsPerSec || 0),
        backgroundColor: '#059669'
      }
    ]
  }), [tenantRows]);

  const matrixRows = [
    ['Incoming Requests', fmtNum(c.incomingRequests), fmtNum(s.incomingRequests)],
    ['Downstream Origin Fetches', fmtNum(c.downstreamFetches), fmtNum(s.downstreamFetches)],
    ['Backend Request Reduction', '—', result.backendRequestReductionPct === null ? '—' : `${fmtNum(result.backendRequestReductionPct, 1)}%`],
    ['Coalesced Requests (Followers)', fmtNum(c.coalescedRequests), fmtNum(s.coalescedRequests)],
    ['Peak Downstream Concurrency', fmtNum(c.peakDownstreamConcurrency), fmtNum(s.peakDownstreamConcurrency)],
    ['Successful Throughput (ops/s)', fmtNum(c.throughputOpsPerSec, 1), fmtNum(s.throughputOpsPerSec, 1)],
    ['Attempted Throughput (ops/s)', fmtNum(c.attemptedThroughputOpsPerSec, 1), fmtNum(s.attemptedThroughputOpsPerSec, 1)],
    ['Cache Hit Rate (%)', `${fmtNum(c.hitRatePct, 1)}%`, `${fmtNum(s.hitRatePct, 1)}%`],
    ['Availability (%)', `${fmtNum(c.availabilityPct, 1)}%`, `${fmtNum(s.availabilityPct, 1)}%`],
    ['P50 / P95 / P99 Latency (ms)', `${fmtNum(c.p50LatencyMs, 2)} / ${fmtNum(c.p95LatencyMs, 2)} / ${fmtNum(c.p99LatencyMs, 2)}`, `${fmtNum(s.p50LatencyMs, 2)} / ${fmtNum(s.p95LatencyMs, 2)} / ${fmtNum(s.p99LatencyMs, 2)}`],
    ['Fresh Cache Hits / Total Fresh OK', `${fmtNum(c.freshCacheHits)} / ${fmtNum(c.freshResponses)}`, `${fmtNum(s.freshCacheHits)} / ${fmtNum(s.freshResponses)}`],
    ['Stale Fallback Serves (STALE_OK)', fmtNum(c.staleResponses), fmtNum(s.staleResponses)],
    ['Failed Requests (UPSTREAM_ERROR)', fmtNum(c.failedResponses), fmtNum(s.failedResponses)],
    ['Rejected Requests (Rate / Overload)', `${fmtNum(c.rejectedResponses)}`, `${fmtNum(s.rejectedResponses)} (${s.rateLimitedRequests} RL / ${s.concurrencyRejections} OL)`]
  ];

  return (
    <div className="bench-stack">
      <div className="meta-strip">
        <span className="pill-live">LIVE MEASUREMENT</span>
        <span>
          <strong>{request.scenarioTitle}</strong> · {request.concurrentClients} clients · {fmtNum(request.requestVolume)} ops · {request.originLatencyMs}ms origin
        </span>
      </div>

      <div className="two-col-charts">
        <ChartPanel title="Backend Protection" subtitle="Fetches vs. coalesced waits & concurrency ceiling" data={backendChart} />
        <ChartPanel title="Latency Percentiles (ms)" subtitle="Monotonic client request latency distribution" data={latencyChart} />
        <ChartPanel title="Throughput (ops/s)" subtitle="Successful vs. attempted closed-loop ops/sec" data={throughputChart} />
        <ChartPanel title="Outcome Distribution" subtitle="Fresh responses, stale fallback, rejections & failures" data={outcomesChart} />
      </div>

      <div className="surface-card">
        <h3>Full Telemetry Comparison Matrix</h3>
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Metric</th>
                <th>Conventional LRU</th>
                <th>Full SurgeShield</th>
              </tr>
            </thead>
            <tbody>
              {matrixRows.map(([label, cv, sv]) => (
                <tr key={label}>
                  <td>{label}</td>
                  <td className="mono">{cv}</td>
                  <td className="mono cell-strong">{sv}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>

      <div className="surface-card">
        <h3>Per-Tenant Breakdown</h3>
        {tenantRows.length > 1 && (
          <div className="subchart-gap">
            <ChartPanel title="Per-Tenant Throughput (ops/s)" data={tenantChart} height={220} />
          </div>
        )}
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Tenant</th>
                <th>Engine</th>
                <th>Incoming</th>
                <th>Origin Fetches</th>
                <th>Fresh / Stale</th>
                <th>Rejected (RL/OL)</th>
                <th>Failed</th>
                <th>Throughput (ops/s)</th>
                <th>P50 / P95 / P99 (ms)</th>
              </tr>
            </thead>
            <tbody>
              {tenantRows.flatMap((row) => [
                row.conv && (
                  <tr key={`${row.id}-c`}>
                    <td className="mono">{row.id}</td>
                    <td>Conventional LRU</td>
                    <td className="mono">{fmtNum(row.conv.incomingRequests)}</td>
                    <td className="mono">{fmtNum(row.conv.downstreamFetches)}</td>
                    <td className="mono">{fmtNum(row.conv.freshResponses)} / {fmtNum(row.conv.staleResponses)}</td>
                    <td className="mono">{fmtNum(row.conv.rejectedResponses)} ({row.conv.rateLimitedRequests}/{row.conv.concurrencyRejections})</td>
                    <td className="mono">{fmtNum(row.conv.failedResponses)}</td>
                    <td className="mono">{fmtNum(row.conv.throughputOpsPerSec, 1)}</td>
                    <td className="mono">{fmtNum(row.conv.p50LatencyMs, 2)} / {fmtNum(row.conv.p95LatencyMs, 2)} / {fmtNum(row.conv.p99LatencyMs, 2)}</td>
                  </tr>
                ),
                row.ss && (
                  <tr key={`${row.id}-s`} className="row-accent">
                    <td className="mono">{row.id}</td>
                    <td>Full SurgeShield</td>
                    <td className="mono">{fmtNum(row.ss.incomingRequests)}</td>
                    <td className="mono cell-strong">{fmtNum(row.ss.downstreamFetches)}</td>
                    <td className="mono">{fmtNum(row.ss.freshResponses)} / {fmtNum(row.ss.staleResponses)}</td>
                    <td className="mono">{fmtNum(row.ss.rejectedResponses)} ({row.ss.rateLimitedRequests}/{row.ss.concurrencyRejections})</td>
                    <td className="mono">{fmtNum(row.ss.failedResponses)}</td>
                    <td className="mono cell-strong">{fmtNum(row.ss.throughputOpsPerSec, 1)}</td>
                    <td className="mono">{fmtNum(row.ss.p50LatencyMs, 2)} / {fmtNum(row.ss.p95LatencyMs, 2)} / {fmtNum(row.ss.p99LatencyMs, 2)}</td>
                  </tr>
                )
              ].filter(Boolean))}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}

function PrerecordedSuiteView({ payload, error }) {
  if (error) {
    return <div className="alert-box">Could not load prerecorded V7 benchmark results: {error}</div>;
  }
  if (!payload) {
    return <div className="empty-panel">Loading prerecorded V7 benchmark suite…</div>;
  }

  const summaries = payload.report?.summaries || [];
  const env = payload.report?.environment;
  const compareIds = ['A', 'B', 'C1', 'D', 'E2'];
  const labels = compareIds.map((id) => {
    const match = summaries.find((s) => s.scenarioId === id);
    return match ? `${id}: ${match.scenarioName}` : id;
  });

  const convFetches = compareIds.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Conventional LRU')?.meanOriginFetchAttempts || 0
  );
  const ssFetches = compareIds.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Full SurgeShield')?.meanOriginFetchAttempts || 0
  );
  const convP99 = compareIds.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Conventional LRU')?.meanP99LatencyMs || 0
  );
  const ssP99 = compareIds.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Full SurgeShield')?.meanP99LatencyMs || 0
  );

  return (
    <div className="bench-stack">
      <div className="meta-strip">
        <span className="pill-prerecorded">PRERECORDED V7 REFERENCE BENCHMARKS</span>
        <span>
          Source: <code>{payload.source}</code>
          {env && ` · ${env.osName} (${env.osArch}, ${env.availableProcessors} CPUs, Java ${env.javaVersion})`}
        </span>
      </div>

      {env?.loadModelNotes && (
        <p className="methodology-note">
          <strong>Methodology Note:</strong> {env.loadModelNotes}
        </p>
      )}

      <div className="two-col-charts">
        <ChartPanel
          title="Mean Origin Fetches (3 Measured Trials)"
          subtitle="After 1 warm-up trial per configuration"
          data={{
            labels,
            datasets: [
              { label: 'Conventional LRU', data: convFetches, backgroundColor: '#f59e0b' },
              { label: 'Full SurgeShield', data: ssFetches, backgroundColor: '#059669' }
            ]
          }}
        />
        <ChartPanel
          title="Mean P99 Latency (ms)"
          subtitle="Individual monotonic request durations"
          data={{
            labels,
            datasets: [
              { label: 'Conventional LRU (ms)', data: convP99, backgroundColor: '#ef4444' },
              { label: 'Full SurgeShield (ms)', data: ssP99, backgroundColor: '#0284c7' }
            ]
          }}
        />
      </div>

      <div className="surface-card">
        <h3>Full Suite Summary (Scenarios A–E, Prerecorded)</h3>
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Scenario</th>
                <th>Configuration</th>
                <th>Clients</th>
                <th>Origin Fetches</th>
                <th>Reduction</th>
                <th>Coalesced</th>
                <th>Peak Conc.</th>
                <th>Succ. Tput (ops/s)</th>
                <th>P99 (ms)</th>
                <th>Avail %</th>
              </tr>
            </thead>
            <tbody>
              {summaries.map((s) => (
                <tr key={`${s.scenarioId}-${s.mode}`} className={s.mode === 'Full SurgeShield' ? 'row-accent' : ''}>
                  <td><strong>{s.scenarioId}</strong> · {s.scenarioName}</td>
                  <td>{s.mode}</td>
                  <td className="mono">{s.clientConcurrency}</td>
                  <td className="mono">{fmtNum(s.meanOriginFetchAttempts, 1)}</td>
                  <td className="mono">{s.backendRequestReductionPct === null ? '—' : `${fmtNum(s.backendRequestReductionPct, 2)}%`}</td>
                  <td className="mono">{fmtNum(s.meanCoalescedRequests, 1)}</td>
                  <td className="mono">{fmtNum(s.meanPeakOriginConcurrency, 1)}</td>
                  <td className="mono">{fmtNum(s.meanSuccessfulThroughputOpsPerSec, 1)}</td>
                  <td className="mono">{fmtNum(s.meanP99LatencyMs, 2)}</td>
                  <td className="mono">{fmtNum(s.meanAvailabilityRate * 100, 1)}%</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
