import React, { useEffect, useMemo, useState } from 'react';
import ChartPanel from './components/ChartPanel.jsx';

const API_BASE = '';

const FALLBACK_BOUNDS = {
  concurrentClients: { min: 1, max: 64 },
  requestVolume: { min: 10, max: 2000 },
  originLatencyMs: { min: 1, max: 250 },
  cacheTtlMs: { min: 50, max: 10000 },
  failureDurationMs: { min: 0, max: 1500 },
  failureProbabilityPct: { min: 0, max: 100 }
};

function fmtNum(n, digits = 0) {
  if (n === null || n === undefined || Number.isNaN(n)) return '—';
  return Number(n).toLocaleString(undefined, {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits
  });
}

function clamp(val, min, max) {
  const num = Number(val);
  if (Number.isNaN(num)) return min;
  return Math.min(max, Math.max(min, Math.round(num)));
}

export default function App() {
  const [activeTab, setActiveTab] = useState('simulator');
  const [health, setHealth] = useState(null);
  const [scenarios, setScenarios] = useState([]);
  const [bounds, setBounds] = useState(FALLBACK_BOUNDS);
  const [selectedScenarioId, setSelectedScenarioId] = useState('HOT_KEY_STAMPEDE');
  const [params, setParams] = useState({
    concurrentClients: 48,
    requestVolume: 480,
    originLatencyMs: 40,
    cacheTtlMs: 2000,
    failureDurationMs: 0,
    failureProbabilityPct: 0
  });

  const [simResult, setSimResult] = useState(null);
  const [simRunning, setSimRunning] = useState(false);
  const [simError, setSimError] = useState(null);

  const [prerecorded, setPrerecorded] = useState(null);
  const [prerecordedError, setPrerecordedError] = useState(null);

  useEffect(() => {
    let cancelled = false;
    async function bootstrap() {
      try {
        const [healthRes, scenariosRes] = await Promise.all([
          fetch(`${API_BASE}/api/health`),
          fetch(`${API_BASE}/api/scenarios`)
        ]);
        if (healthRes.ok && !cancelled) {
          setHealth(await healthRes.json());
        }
        if (scenariosRes.ok && !cancelled) {
          const payload = await scenariosRes.json();
          setScenarios(payload.scenarios || []);
          if (payload.bounds) setBounds(payload.bounds);
          const initial = (payload.scenarios || []).find((s) => s.id === 'HOT_KEY_STAMPEDE')
            || (payload.scenarios || [])[0];
          if (initial) {
            setSelectedScenarioId(initial.id);
            setParams({ ...initial.defaults });
            runSimulation(initial.id, initial.defaults);
          }
        }
      } catch (err) {
        if (!cancelled) {
          setSimError(`Unable to connect to Demo API: ${err.message}`);
        }
      }
    }
    bootstrap();
    return () => { cancelled = true; };
  }, []);

  useEffect(() => {
    if (activeTab !== 'prerecorded' || prerecorded || prerecordedError) return;
    fetch(`${API_BASE}/api/prerecorded`)
      .then(async (res) => {
        const body = await res.json();
        if (!res.ok) throw new Error(body.message || `HTTP ${res.status}`);
        setPrerecorded(body);
      })
      .catch((err) => setPrerecordedError(err.message));
  }, [activeTab, prerecorded, prerecordedError]);

  const selectedScenario = useMemo(
    () => scenarios.find((s) => s.id === selectedScenarioId) || null,
    [scenarios, selectedScenarioId]
  );

  async function runSimulation(scenarioId = selectedScenarioId, overrideParams = params) {
    setSimRunning(true);
    setSimError(null);
    try {
      const res = await fetch(`${API_BASE}/api/simulate`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          scenario: scenarioId,
          ...overrideParams
        })
      });
      const data = await res.json();
      if (!res.ok) {
        throw new Error(data.message || `Simulation failed with HTTP ${res.status}`);
      }
      setSimResult(data);
      const h = await fetch(`${API_BASE}/api/health`);
      if (h.ok) setHealth(await h.json());
    } catch (err) {
      setSimError(err.message);
    } finally {
      setSimRunning(false);
    }
  }

  function handleSelectScenario(scenario) {
    setSelectedScenarioId(scenario.id);
    setParams({ ...scenario.defaults });
  }

  function updateParam(key, rawValue) {
    const b = bounds[key] || { min: 0, max: 10000 };
    setParams((prev) => ({
      ...prev,
      [key]: clamp(rawValue, b.min, b.max)
    }));
  }

  return (
    <div className="app-shell">
      <header className="topbar">
        <div className="brand-wrap">
          <div className="brand-badge">SS</div>
          <div>
            <h1>SurgeShield</h1>
            <p className="tagline">Traffic-Resilient Caching Engine · Live Stampede &amp; Resilience Simulator</p>
          </div>
        </div>
        <div className="topbar-right">
          <div className="tab-pills" role="tablist">
            <button
              type="button"
              className={`tab-btn ${activeTab === 'simulator' ? 'active' : ''}`}
              onClick={() => setActiveTab('simulator')}
            >
              Live Simulator
            </button>
            <button
              type="button"
              className={`tab-btn ${activeTab === 'prerecorded' ? 'active' : ''}`}
              onClick={() => setActiveTab('prerecorded')}
            >
              Prerecorded Benchmarks (V7)
            </button>
          </div>
          {health && (
            <div className="health-pill" title="Core TCP cache ports are loopback-isolated behind the controlled Demo API">
              <span className="dot-live" />
              <span>API {health.status} · Sessions {health.activeSimulations}/{health.maxConcurrentSimulations}</span>
            </div>
          )}
        </div>
      </header>

      <section className="explainer-strip">
        <div className="explainer-intro">
          <h2>Why Conventional Caches Struggle Under Real Traffic</h2>
          <p>
            When thousands of users request an uncached or expired key at once — or when a downstream backend stalls —
            a standard cache lets every overlapping miss hit the database simultaneously (a <strong>cache stampede</strong>).
            Every run below executes real Java TCP + HTTP/1.1 loopback requests comparing a conventional LRU cache against SurgeShield.
          </p>
        </div>
        <div className="mechanism-grid">
          <div className="mech-card">
            <span className="mech-tag">Singleflight</span>
            <strong>1 Fetch Per Missing Key</strong>
            <p>Concurrent misses share one upstream `CompletableFuture` instead of multiplying backend load.</p>
          </div>
          <div className="mech-card">
            <span className="mech-tag">Concurrency Limit</span>
            <strong>Bounded Origin Semaphores</strong>
            <p>Caps simultaneous downstream calls globally and per tenant so slow origins cannot cascade.</p>
          </div>
          <div className="mech-card">
            <span className="mech-tag">Stale Resilience</span>
            <strong>Graceful Stale Serving</strong>
            <p>Retains stale values past fresh TTL to shield users during outages and background refreshes.</p>
          </div>
          <div className="mech-card">
            <span className="mech-tag">Rate Limiter</span>
            <strong>Per-Tenant Token Buckets</strong>
            <p>Throttles noisy burst tenants at ingress while keeping healthy tenants fast.</p>
          </div>
        </div>
      </section>

      {activeTab === 'simulator' ? (
        <main className="simulator-layout">
          <aside className="controls-panel">
            <div className="panel-section">
              <div className="section-heading">
                <h3>1. Failure Scenario</h3>
                <span className="safety-pill">Safe Bounds Enforced</span>
              </div>
              <div className="scenario-list">
                {scenarios.map((sc) => (
                  <button
                    key={sc.id}
                    type="button"
                    className={`scenario-card ${selectedScenarioId === sc.id ? 'selected' : ''}`}
                    onClick={() => handleSelectScenario(sc)}
                  >
                    <div className="scenario-title">{sc.title}</div>
                    <div className="scenario-desc">{sc.description}</div>
                  </button>
                ))}
              </div>
            </div>

            <div className="panel-section">
              <h3>2. Workload &amp; Fault Parameters</h3>
              <div className="slider-group">
                <ControlSlider
                  label="Concurrent Clients"
                  value={params.concurrentClients}
                  bounds={bounds.concurrentClients}
                  unit=""
                  onChange={(v) => updateParam('concurrentClients', v)}
                />
                <ControlSlider
                  label="Request Volume"
                  value={params.requestVolume}
                  bounds={bounds.requestVolume}
                  step={10}
                  unit=" ops"
                  onChange={(v) => updateParam('requestVolume', v)}
                />
                <ControlSlider
                  label="Origin Latency"
                  value={params.originLatencyMs}
                  bounds={bounds.originLatencyMs}
                  unit=" ms"
                  onChange={(v) => updateParam('originLatencyMs', v)}
                />
                <ControlSlider
                  label="Cache Fresh TTL"
                  value={params.cacheTtlMs}
                  bounds={bounds.cacheTtlMs}
                  step={50}
                  unit=" ms"
                  onChange={(v) => updateParam('cacheTtlMs', v)}
                />
                <ControlSlider
                  label="Outage Duration"
                  value={params.failureDurationMs}
                  bounds={bounds.failureDurationMs}
                  step={50}
                  unit=" ms"
                  onChange={(v) => updateParam('failureDurationMs', v)}
                />
                <ControlSlider
                  label="Failure Probability"
                  value={params.failureProbabilityPct}
                  bounds={bounds.failureProbabilityPct}
                  unit="%"
                  onChange={(v) => updateParam('failureProbabilityPct', v)}
                />
              </div>

              <div className="action-row">
                <button
                  type="button"
                  className="run-btn"
                  disabled={simRunning}
                  onClick={() => runSimulation(selectedScenarioId, params)}
                >
                  {simRunning ? 'Running Live TCP Comparison…' : 'Run Live Comparison'}
                </button>
                {selectedScenario && (
                  <button
                    type="button"
                    className="reset-btn"
                    disabled={simRunning}
                    onClick={() => {
                      const defs = { ...selectedScenario.defaults };
                      setParams(defs);
                      runSimulation(selectedScenario.id, defs);
                    }}
                  >
                    Reset &amp; Run
                  </button>
                )}
              </div>
              <p className="demo-safety-note">
                Demo runs target an internal loopback origin simulator using synthetic payloads; arbitrary URLs are disabled.
              </p>
            </div>
          </aside>

          <section className="results-panel">
            {simError && (
              <div className="error-banner" role="alert">
                <strong>Simulation notice:</strong> {simError}
              </div>
            )}

            {!simResult && !simError && (
              <div className="empty-state">
                {simRunning
                  ? 'Executing Conventional LRU vs. Full SurgeShield over loopback TCP…'
                  : 'Choose a scenario and click "Run Live Comparison" to inspect real telemetry.'}
              </div>
            )}

            {simResult && (
              <LiveResultsView result={simResult} simRunning={simRunning} />
            )}
          </section>
        </main>
      ) : (
        <PrerecordedBenchmarksView
          payload={prerecorded}
          error={prerecordedError}
        />
      )}
    </div>
  );
}

function ControlSlider({ label, value, bounds, step = 1, unit, onChange }) {
  return (
    <label className="control-item">
      <div className="control-label-row">
        <span>{label}</span>
        <span className="control-val">
          {fmtNum(value)}{unit} <small>({bounds.min}–{fmtNum(bounds.max)})</small>
        </span>
      </div>
      <input
        type="range"
        min={bounds.min}
        max={bounds.max}
        step={step}
        value={value}
        onChange={(e) => onChange(e.target.value)}
      />
    </label>
  );
}

function LiveResultsView({ result, simRunning }) {
  const { conventional: c, surgeShield: s, request } = result;
  const reduction = result.backendRequestReductionPct;

  const backendChartData = useMemo(() => ({
    labels: ['Downstream Fetches', 'Coalesced Requests', 'Peak Origin Concurrency'],
    datasets: [
      {
        label: 'Conventional LRU',
        data: [c.downstreamFetches, c.coalescedRequests, c.peakDownstreamConcurrency],
        backgroundColor: 'rgba(245, 158, 11, 0.78)',
        borderColor: '#f59e0b',
        borderWidth: 1
      },
      {
        label: 'Full SurgeShield',
        data: [s.downstreamFetches, s.coalescedRequests, s.peakDownstreamConcurrency],
        backgroundColor: 'rgba(16, 185, 129, 0.82)',
        borderColor: '#10b981',
        borderWidth: 1
      }
    ]
  }), [c, s]);

  const latencyChartData = useMemo(() => ({
    labels: ['Mean', 'P50', 'P95', 'P99'],
    datasets: [
      {
        label: 'Conventional LRU (ms)',
        data: [c.meanLatencyMs, c.p50LatencyMs, c.p95LatencyMs, c.p99LatencyMs],
        backgroundColor: 'rgba(239, 68, 68, 0.72)',
        borderColor: '#ef4444',
        borderWidth: 1
      },
      {
        label: 'Full SurgeShield (ms)',
        data: [s.meanLatencyMs, s.p50LatencyMs, s.p95LatencyMs, s.p99LatencyMs],
        backgroundColor: 'rgba(6, 182, 212, 0.80)',
        borderColor: '#06b6d4',
        borderWidth: 1
      }
    ]
  }), [c, s]);

  const throughputChartData = useMemo(() => ({
    labels: ['Successful Throughput (ops/s)', 'Attempted Throughput (ops/s)'],
    datasets: [
      {
        label: 'Conventional LRU',
        data: [c.throughputOpsPerSec, c.attemptedThroughputOpsPerSec],
        backgroundColor: 'rgba(245, 158, 11, 0.78)',
        borderColor: '#f59e0b',
        borderWidth: 1
      },
      {
        label: 'Full SurgeShield',
        data: [s.throughputOpsPerSec, s.attemptedThroughputOpsPerSec],
        backgroundColor: 'rgba(16, 185, 129, 0.82)',
        borderColor: '#10b981',
        borderWidth: 1
      }
    ]
  }), [c, s]);

  const outcomeChartData = useMemo(() => ({
    labels: ['Fresh OK', 'Stale OK', 'Rejected (Rate/Load)', 'Failed (Upstream Error)'],
    datasets: [
      {
        label: 'Conventional LRU',
        data: [c.freshResponses, c.staleResponses, c.rejectedResponses, c.failedResponses],
        backgroundColor: 'rgba(245, 158, 11, 0.78)',
        borderColor: '#f59e0b',
        borderWidth: 1
      },
      {
        label: 'Full SurgeShield',
        data: [s.freshResponses, s.staleResponses, s.rejectedResponses, s.failedResponses],
        backgroundColor: 'rgba(16, 185, 129, 0.82)',
        borderColor: '#10b981',
        borderWidth: 1
      }
    ]
  }), [c, s]);

  const tenantRows = useMemo(() => {
    const ids = Array.from(new Set([
      ...Object.keys(c.perTenant || {}),
      ...Object.keys(s.perTenant || {})
    ]));
    return ids.map((id) => ({
      id,
      conv: c.perTenant?.[id],
      ss: s.perTenant?.[id]
    }));
  }, [c.perTenant, s.perTenant]);

  const tenantThroughputChartData = useMemo(() => ({
    labels: tenantRows.map((r) => r.id),
    datasets: [
      {
        label: 'Conventional Successful ops/s',
        data: tenantRows.map((r) => r.conv?.throughputOpsPerSec || 0),
        backgroundColor: 'rgba(245, 158, 11, 0.78)'
      },
      {
        label: 'SurgeShield Successful ops/s',
        data: tenantRows.map((r) => r.ss?.throughputOpsPerSec || 0),
        backgroundColor: 'rgba(16, 185, 129, 0.82)'
      }
    ]
  }), [tenantRows]);

  const summaryRows = [
    ['Incoming Requests', fmtNum(c.incomingRequests), fmtNum(s.incomingRequests)],
    ['Downstream Origin Fetches', fmtNum(c.downstreamFetches), fmtNum(s.downstreamFetches)],
    ['Coalesced Requests (Followers)', fmtNum(c.coalescedRequests), fmtNum(s.coalescedRequests)],
    ['Peak Downstream Concurrency', fmtNum(c.peakDownstreamConcurrency), fmtNum(s.peakDownstreamConcurrency)],
    ['Successful Throughput (ops/s)', fmtNum(c.throughputOpsPerSec, 1), fmtNum(s.throughputOpsPerSec, 1)],
    ['Attempted Throughput (ops/s)', fmtNum(c.attemptedThroughputOpsPerSec, 1), fmtNum(s.attemptedThroughputOpsPerSec, 1)],
    ['Cache Hit Rate (%)', `${fmtNum(c.hitRatePct, 1)}%`, `${fmtNum(s.hitRatePct, 1)}%`],
    ['Availability (%)', `${fmtNum(c.availabilityPct, 1)}%`, `${fmtNum(s.availabilityPct, 1)}%`],
    ['P50 Latency (ms)', `${fmtNum(c.p50LatencyMs, 2)} ms`, `${fmtNum(s.p50LatencyMs, 2)} ms`],
    ['P95 Latency (ms)', `${fmtNum(c.p95LatencyMs, 2)} ms`, `${fmtNum(s.p95LatencyMs, 2)} ms`],
    ['P99 Latency (ms)', `${fmtNum(c.p99LatencyMs, 2)} ms`, `${fmtNum(s.p99LatencyMs, 2)} ms`],
    ['Fresh Responses (OK)', fmtNum(c.freshResponses), fmtNum(s.freshResponses)],
    ['Stale Responses (STALE_OK)', fmtNum(c.staleResponses), fmtNum(s.staleResponses)],
    ['Failed Requests (UPSTREAM_ERROR)', fmtNum(c.failedResponses), fmtNum(s.failedResponses)],
    ['Rejected Requests (Rate + Overload)', fmtNum(c.rejectedResponses), `${fmtNum(s.rejectedResponses)} (${fmtNum(s.rateLimitedRequests)} RL / ${fmtNum(s.concurrencyRejections)} OL)`]
  ];

  return (
    <div className={`results-content ${simRunning ? 'dimmed' : ''}`}>
      <div className="run-meta-bar">
        <div className="meta-badges">
          <span className="badge-live">LIVE MEASUREMENT</span>
          <span className="badge-neutral">{request.scenarioTitle}</span>
          <span className="badge-neutral">{request.concurrentClients} clients · {fmtNum(request.requestVolume)} ops · {request.originLatencyMs}ms origin</span>
        </div>
        <span className="run-duration">Completed in {result.totalDurationMs} ms</span>
      </div>

      <div className="narrative-box">
        <strong>Observed Outcome:</strong>{' '}
        Conventional LRU issued <b>{fmtNum(c.downstreamFetches)}</b> downstream origin fetches
        (peak concurrency <b>{c.peakDownstreamConcurrency}</b>, P99 <b>{fmtNum(c.p99LatencyMs, 2)} ms</b>),
        whereas SurgeShield issued <b>{fmtNum(s.downstreamFetches)}</b> fetches
        {reduction !== null && (
          <> (<b>{fmtNum(reduction, 1)}% backend request reduction</b>)</>
        )}
        , coalesced <b>{fmtNum(s.coalescedRequests)}</b> duplicate misses, served <b>{fmtNum(s.staleResponses)}</b> stale responses cleanly,
        and recorded P99 latency of <b>{fmtNum(s.p99LatencyMs, 2)} ms</b>.
      </div>

      <div className="kpi-grid">
        <KpiCard
          label="Backend Request Reduction"
          value={reduction === null ? 'N/A' : `${fmtNum(reduction, 1)}%`}
          sub={`${fmtNum(c.downstreamFetches)} -> ${fmtNum(s.downstreamFetches)} origin fetches`}
          accent="emerald"
        />
        <KpiCard
          label="Peak Downstream Concurrency"
          value={`${c.peakDownstreamConcurrency} -> ${s.peakDownstreamConcurrency}`}
          sub={`Coalesced waits: ${fmtNum(s.coalescedRequests)}`}
          accent="cyan"
        />
        <KpiCard
          label="P99 Latency (Conv vs SS)"
          value={`${fmtNum(s.p99LatencyMs, 2)} ms`}
          sub={`Conventional P99: ${fmtNum(c.p99LatencyMs, 2)} ms`}
          accent="cyan"
        />
        <KpiCard
          label="Throughput (Successful)"
          value={`${fmtNum(s.throughputOpsPerSec, 0)} ops/s`}
          sub={`Conventional: ${fmtNum(c.throughputOpsPerSec, 0)} ops/s`}
          accent="emerald"
        />
        <KpiCard
          label="Cache Hit Rate / Stale Serves"
          value={`${fmtNum(s.hitRatePct, 1)}% hit`}
          sub={`Fresh ${fmtNum(s.freshResponses)} · Stale ${fmtNum(s.staleResponses)}`}
          accent="neutral"
        />
        <KpiCard
          label="Failures vs. Protected Rejections"
          value={`${fmtNum(s.failedResponses)} failed`}
          sub={`Conv failed: ${fmtNum(c.failedResponses)} · SS rejected: ${fmtNum(s.rejectedResponses)}`}
          accent={s.failedResponses < c.failedResponses ? 'emerald' : 'amber'}
        />
      </div>

      <div className="charts-grid">
        <ChartPanel
          title="Backend Protection & Coalescing"
          subtitle="Lower downstream fetches & peak concurrency shield the origin"
          data={backendChartData}
        />
        <ChartPanel
          title="End-to-End Request Latency (ms)"
          subtitle="Individual request monotonic durations (lower is faster)"
          data={latencyChartData}
        />
        <ChartPanel
          title="Throughput Comparison (ops/s)"
          subtitle="Measured over closed-loop client wall duration"
          data={throughputChartData}
        />
        <ChartPanel
          title="Request Outcomes Breakdown"
          subtitle="Fresh hits, stale fallbacks, bounded rejections & origin failures"
          data={outcomeChartData}
        />
      </div>

      <div className="table-card">
        <h3>Side-by-Side Measurement Matrix</h3>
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
              {summaryRows.map(([metric, convVal, ssVal]) => (
                <tr key={metric}>
                  <td>{metric}</td>
                  <td className="mono">{convVal}</td>
                  <td className="mono highlight-ss">{ssVal}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>

      <div className="table-card">
        <h3>Per-Tenant Performance Breakdown</h3>
        {tenantRows.length > 1 && (
          <div className="tenant-chart-wrap">
            <ChartPanel
              title="Per-Tenant Successful Throughput (ops/s)"
              subtitle="Demonstrates noisy-neighbor isolation across independent tenant namespaces"
              data={tenantThroughputChartData}
            />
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
                  <tr key={`${row.id}-conv`}>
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
                  <tr key={`${row.id}-ss`} className="row-surgeshield">
                    <td className="mono">{row.id}</td>
                    <td>Full SurgeShield</td>
                    <td className="mono">{fmtNum(row.ss.incomingRequests)}</td>
                    <td className="mono highlight-ss">{fmtNum(row.ss.downstreamFetches)}</td>
                    <td className="mono">{fmtNum(row.ss.freshResponses)} / {fmtNum(row.ss.staleResponses)}</td>
                    <td className="mono">{fmtNum(row.ss.rejectedResponses)} ({row.ss.rateLimitedRequests}/{row.ss.concurrencyRejections})</td>
                    <td className="mono">{fmtNum(row.ss.failedResponses)}</td>
                    <td className="mono highlight-ss">{fmtNum(row.ss.throughputOpsPerSec, 1)}</td>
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

function KpiCard({ label, value, sub, accent }) {
  return (
    <div className={`kpi-card accent-${accent}`}>
      <div className="kpi-label">{label}</div>
      <div className="kpi-value">{value}</div>
      <div className="kpi-sub">{sub}</div>
    </div>
  );
}

function PrerecordedBenchmarksView({ payload, error }) {
  if (error) {
    return (
      <main className="prerecorded-layout">
        <div className="error-banner">Could not load prerecorded V7 benchmark results: {error}</div>
      </main>
    );
  }
  if (!payload) {
    return (
      <main className="prerecorded-layout">
        <div className="empty-state">Loading prerecorded V7 benchmark suite results…</div>
      </main>
    );
  }

  const summaries = payload.report?.summaries || [];
  const env = payload.report?.environment;
  const compareScenarios = ['A', 'B', 'C1', 'D', 'E2'];
  const chartLabels = compareScenarios.map((id) => {
    const match = summaries.find((s) => s.scenarioId === id);
    return match ? `${id}: ${match.scenarioName}` : id;
  });

  const convFetches = compareScenarios.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Conventional LRU')?.meanOriginFetchAttempts || 0
  );
  const ssFetches = compareScenarios.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Full SurgeShield')?.meanOriginFetchAttempts || 0
  );
  const convP99 = compareScenarios.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Conventional LRU')?.meanP99LatencyMs || 0
  );
  const ssP99 = compareScenarios.map((id) =>
    summaries.find((s) => s.scenarioId === id && s.mode === 'Full SurgeShield')?.meanP99LatencyMs || 0
  );

  return (
    <main className="prerecorded-layout">
      <div className="prerecorded-banner">
        <span className="badge-prerecorded">PRERECORDED V7 REFERENCE BENCHMARKS</span>
        <span>
          Measured offline from <code>{payload.source}</code>
          {env && ` · ${env.osName} (${env.osArch}, ${env.availableProcessors} CPUs, Java ${env.javaVersion})`}
        </span>
      </div>

      <div className="charts-grid">
        <ChartPanel
          title="Prerecorded Origin Fetches Across Scenarios"
          subtitle="Mean origin fetch attempts across 3 measured trials (after 1 warm-up)"
          data={{
            labels: chartLabels,
            datasets: [
              { label: 'Conventional LRU', data: convFetches, backgroundColor: 'rgba(245, 158, 11, 0.78)' },
              { label: 'Full SurgeShield', data: ssFetches, backgroundColor: 'rgba(16, 185, 129, 0.82)' }
            ]
          }}
        />
        <ChartPanel
          title="Prerecorded P99 Latency Across Scenarios (ms)"
          subtitle="Mean P99 round-trip latency across 3 measured trials"
          data={{
            labels: chartLabels,
            datasets: [
              { label: 'Conventional LRU (ms)', data: convP99, backgroundColor: 'rgba(239, 68, 68, 0.72)' },
              { label: 'Full SurgeShield (ms)', data: ssP99, backgroundColor: 'rgba(6, 182, 212, 0.80)' }
            ]
          }}
        />
      </div>

      <div className="table-card">
        <h3>Complete V7 Benchmark Results (Prerecorded Reference)</h3>
        <div className="table-scroll">
          <table>
            <thead>
              <tr>
                <th>Scenario</th>
                <th>Mode</th>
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
                <tr key={`${s.scenarioId}-${s.mode}`} className={s.mode === 'Full SurgeShield' ? 'row-surgeshield' : ''}>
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
    </main>
  );
}
