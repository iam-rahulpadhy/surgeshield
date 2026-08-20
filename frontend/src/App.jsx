import React, { useEffect, useMemo, useRef, useState } from 'react';
import ChartPanel from './components/ChartPanel.jsx';
import TrafficVisualizer from './components/TrafficVisualizer.jsx';
import BenchmarksPage from './components/BenchmarksPage.jsx';
import ArchitecturePage from './components/ArchitecturePage.jsx';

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
  const [page, setPage] = useState('demo');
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
  const [chartMode, setChartMode] = useState('backend');

  const [prerecorded, setPrerecorded] = useState(null);
  const [prerecordedError, setPrerecordedError] = useState(null);

  const simulatorRef = useRef(null);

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
          const list = payload.scenarios || [];
          setScenarios(list);
          if (payload.bounds) setBounds(payload.bounds);
          const initial = list.find((s) => s.id === 'HOT_KEY_STAMPEDE') || list[0];
          if (initial) {
            setSelectedScenarioId(initial.id);
            setParams({ ...initial.defaults });
            runSimulation(initial.id, initial.defaults);
          }
        }
      } catch (err) {
        if (!cancelled) {
          setSimError(`Unable to reach Demo API: ${err.message}`);
        }
      }
    }
    bootstrap();
    return () => { cancelled = true; };
  }, []);

  useEffect(() => {
    if (page !== 'benchmarks' || prerecorded || prerecordedError) return;
    fetch(`${API_BASE}/api/prerecorded`)
      .then(async (res) => {
        const body = await res.json();
        if (!res.ok) throw new Error(body.message || `HTTP ${res.status}`);
        setPrerecorded(body);
      })
      .catch((err) => setPrerecordedError(err.message));
  }, [page, prerecorded, prerecordedError]);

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

  function handlePresetClick(sc) {
    if (simRunning) return;
    const nextParams = { ...sc.defaults };
    setSelectedScenarioId(sc.id);
    setParams(nextParams);
    runSimulation(sc.id, nextParams);
  }

  function handleHeroCta() {
    if (page !== 'demo') {
      setPage('demo');
    }
    const targetScenario = scenarios.find((s) => s.id === selectedScenarioId);
    if (targetScenario && !simRunning) {
      runSimulation(selectedScenarioId, params);
    }
    setTimeout(() => {
      simulatorRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }, 40);
  }

  function updateParam(key, rawValue) {
    const b = bounds[key] || { min: 0, max: 10000 };
    setParams((prev) => ({
      ...prev,
      [key]: clamp(rawValue, b.min, b.max)
    }));
  }

  return (
    <div className="site-shell">
      <header className="site-nav">
        <div className="nav-inner">
          <button type="button" className="brand-link" onClick={() => setPage('demo')}>
            <span className="brand-mark">SS</span>
            <span className="brand-name">SurgeShield</span>
          </button>

          <nav className="nav-links" aria-label="Main navigation">
            <button
              type="button"
              className={`nav-btn ${page === 'demo' ? 'active' : ''}`}
              onClick={() => setPage('demo')}
            >
              Demo
            </button>
            <button
              type="button"
              className={`nav-btn ${page === 'benchmarks' ? 'active' : ''}`}
              onClick={() => setPage('benchmarks')}
            >
              Technical Benchmarks
            </button>
            <button
              type="button"
              className={`nav-btn ${page === 'architecture' ? 'active' : ''}`}
              onClick={() => setPage('architecture')}
            >
              Architecture
            </button>
          </nav>

          <div className="nav-status">
            <span className={`status-dot ${health ? 'online' : ''}`} />
            <span>{health ? `Live Java Engine` : 'Connecting…'}</span>
          </div>
        </div>
      </header>

      {page === 'demo' && (
        <main>
          {/* 1. LANDING HERO */}
          <section className="hero-section">
            <div className="hero-inner">
              <span className="eyebrow">Java 25 · Virtual Threads · Traffic Resilience</span>
              <h1>When traffic surges, stay online.</h1>
              <p className="hero-copy">
                See how SurgeShield protects backend services from overwhelming cache stampedes, slow origins, and downstream outages.
              </p>
              <div className="hero-actions">
                <button
                  type="button"
                  className="primary-btn"
                  disabled={simRunning}
                  onClick={handleHeroCta}
                >
                  {simRunning ? 'Simulating Traffic Spike…' : 'Simulate a traffic spike'}
                </button>
                <button
                  type="button"
                  className="secondary-btn"
                  onClick={() => setPage('architecture')}
                >
                  How it works
                </button>
              </div>
            </div>
          </section>

          {/* 2. INTERACTIVE SIMULATOR + FOCUSED RESULTS */}
          <section className="demo-section" ref={simulatorRef} id="simulator">
            <div className="section-top">
              <div className="scenario-pills" role="tablist" aria-label="Failure scenarios">
                {scenarios.map((sc) => (
                  <button
                    key={sc.id}
                    type="button"
                    disabled={simRunning}
                    className={`scenario-pill ${selectedScenarioId === sc.id ? 'active' : ''}`}
                    onClick={() => handlePresetClick(sc)}
                  >
                    {sc.title}
                  </button>
                ))}
              </div>

              {selectedScenario && (
                <p className="scenario-summary">{selectedScenario.description}</p>
              )}
            </div>

            {simError && (
              <div className="alert-box" role="alert">
                {simError}
              </div>
            )}

            <TrafficVisualizer
              result={simResult}
              running={simRunning}
              onReplay={() => {}}
            />

            {/* 3. RESULTS: 4 KEY COMPARISON METRICS */}
            {simResult && (
              <DemoResultsSection
                result={simResult}
                chartMode={chartMode}
                onChartModeChange={setChartMode}
                onOpenBenchmarks={() => setPage('benchmarks')}
              />
            )}

            {/* 4. COLLAPSIBLE ADVANCED CONTROLS */}
            <details className="advanced-drawer">
              <summary>
                <span>Advanced workload configuration</span>
                <span className="drawer-meta">
                  {params.concurrentClients} clients · {fmtNum(params.requestVolume)} ops · {params.originLatencyMs}ms origin
                </span>
              </summary>
              <div className="drawer-body">
                <div className="sliders-grid">
                  <ControlSlider
                    label="Concurrent Clients"
                    value={params.concurrentClients}
                    bounds={bounds.concurrentClients}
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
                <div className="drawer-footer">
                  <span className="bounds-note">
                    Bounded public demo running real Java TCP + HTTP/1.1 loopback traffic. Arbitrary origin URLs are disabled.
                  </span>
                  <div className="drawer-actions">
                    {selectedScenario && (
                      <button
                        type="button"
                        className="secondary-btn"
                        disabled={simRunning}
                        onClick={() => {
                          const defs = { ...selectedScenario.defaults };
                          setParams(defs);
                          runSimulation(selectedScenario.id, defs);
                        }}
                      >
                        Reset preset
                      </button>
                    )}
                    <button
                      type="button"
                      className="primary-btn"
                      disabled={simRunning}
                      onClick={() => runSimulation(selectedScenarioId, params)}
                    >
                      {simRunning ? 'Running…' : 'Apply & Re-run'}
                    </button>
                  </div>
                </div>
              </div>
            </details>
          </section>
        </main>
      )}

      {page === 'benchmarks' && (
        <BenchmarksPage
          liveResult={simResult}
          prerecorded={prerecorded}
          prerecordedError={prerecordedError}
          onBackToDemo={() => setPage('demo')}
        />
      )}

      {page === 'architecture' && (
        <ArchitecturePage onRunDemo={() => setPage('demo')} />
      )}
    </div>
  );
}

function DemoResultsSection({ result, chartMode, onChartModeChange, onOpenBenchmarks }) {
  const { conventional: c, surgeShield: s, backendRequestReductionPct: reduction } = result;

  const chartConfig = useMemo(() => {
    if (chartMode === 'latency') {
      return {
        title: 'Tail Latency Comparison (ms)',
        subtitle: 'Lower latency keeps user responses snappy under load',
        data: {
          labels: ['P50 (Median)', 'P95', 'P99 (Tail)'],
          datasets: [
            { label: 'Conventional LRU (ms)', data: [c.p50LatencyMs, c.p95LatencyMs, c.p99LatencyMs], backgroundColor: '#ef4444' },
            { label: 'Full SurgeShield (ms)', data: [s.p50LatencyMs, s.p95LatencyMs, s.p99LatencyMs], backgroundColor: '#059669' }
          ]
        }
      };
    }
    if (chartMode === 'outcomes') {
      return {
        title: 'How Requests Resolved',
        subtitle: 'Fresh hits vs. graceful stale serves, shed surges, and errors',
        data: {
          labels: ['Fresh Served', 'Stale Fallback', 'Shed Excess', 'Failed (Error)'],
          datasets: [
            { label: 'Conventional LRU', data: [c.freshResponses, c.staleResponses, c.rejectedResponses, c.failedResponses], backgroundColor: '#f59e0b' },
            { label: 'Full SurgeShield', data: [s.freshResponses, s.staleResponses, s.rejectedResponses, s.failedResponses], backgroundColor: '#059669' }
          ]
        }
      };
    }
    return {
      title: 'Backend Load Impact',
      subtitle: 'Fetches reaching origin vs. duplicate requests absorbed in-memory',
      data: {
        labels: ['Origin Fetches', 'Peak Origin Concurrency', 'Coalesced in Memory'],
        datasets: [
          { label: 'Conventional LRU', data: [c.downstreamFetches, c.peakDownstreamConcurrency, c.coalescedRequests], backgroundColor: '#f59e0b' },
          { label: 'Full SurgeShield', data: [s.downstreamFetches, s.peakDownstreamConcurrency, s.coalescedRequests], backgroundColor: '#059669' }
        ]
      }
    };
  }, [chartMode, c, s]);

  return (
    <div className="results-block">
      <div className="four-kpis">
        <div className="kpi-tile">
          <span className="kpi-title">Backend Requests</span>
          <div className="kpi-headline">
            <span className="kpi-before">{fmtNum(c.downstreamFetches)}</span>
            <span className="kpi-arrow">→</span>
            <span className="kpi-after">{fmtNum(s.downstreamFetches)}</span>
          </div>
          <span className="kpi-delta">
            {reduction === null ? 'Same fetch count' : `${fmtNum(reduction, 1)}% fewer origin calls`}
          </span>
        </div>

        <div className="kpi-tile">
          <span className="kpi-title">Peak Backend Concurrency</span>
          <div className="kpi-headline">
            <span className="kpi-before">{c.peakDownstreamConcurrency}×</span>
            <span className="kpi-arrow">→</span>
            <span className="kpi-after">{s.peakDownstreamConcurrency}×</span>
          </div>
          <span className="kpi-delta">
            {fmtNum(s.coalescedRequests)} misses coalesced in-memory
          </span>
        </div>

        <div className="kpi-tile">
          <span className="kpi-title">Tail Latency (P99)</span>
          <div className="kpi-headline">
            <span className="kpi-before">{fmtNum(c.p99LatencyMs, 1)}ms</span>
            <span className="kpi-arrow">→</span>
            <span className="kpi-after">{fmtNum(s.p99LatencyMs, 1)}ms</span>
          </div>
          <span className="kpi-delta">
            Throughput: {fmtNum(s.throughputOpsPerSec, 0)} ops/s
          </span>
        </div>

        <div className="kpi-tile">
          <span className="kpi-title">User Availability</span>
          <div className="kpi-headline">
            <span className="kpi-before">{fmtNum(c.availabilityPct, 0)}%</span>
            <span className="kpi-arrow">→</span>
            <span className="kpi-after">{fmtNum(s.availabilityPct, 0)}%</span>
          </div>
          <span className="kpi-delta">
            {s.staleResponses > 0
              ? `${fmtNum(s.staleResponses)} kept online via stale data`
              : s.rejectedResponses > 0
                ? `${fmtNum(s.rejectedResponses)} abusive burst reqs shed`
                : `${fmtNum(s.failedResponses)} backend errors`}
          </span>
        </div>
      </div>

      <div className="focused-chart-card">
        <div className="focused-chart-bar">
          <div className="segmented-tabs">
            <button
              type="button"
              className={`seg-btn ${chartMode === 'backend' ? 'active' : ''}`}
              onClick={() => onChartModeChange('backend')}
            >
              Backend Load
            </button>
            <button
              type="button"
              className={`seg-btn ${chartMode === 'latency' ? 'active' : ''}`}
              onClick={() => onChartModeChange('latency')}
            >
              Latency (ms)
            </button>
            <button
              type="button"
              className={`seg-btn ${chartMode === 'outcomes' ? 'active' : ''}`}
              onClick={() => onChartModeChange('outcomes')}
            >
              Request Outcomes
            </button>
          </div>
          <button type="button" className="text-link-btn" onClick={onOpenBenchmarks}>
            Inspect full raw metrics &amp; per-tenant stats →
          </button>
        </div>

        <ChartPanel
          title={chartConfig.title}
          subtitle={chartConfig.subtitle}
          data={chartConfig.data}
          height={240}
        />
      </div>
    </div>
  );
}

function ControlSlider({ label, value, bounds, step = 1, unit = '', onChange }) {
  return (
    <label className="slider-field">
      <div className="slider-head">
        <span>{label}</span>
        <span className="mono">{fmtNum(value)}{unit}</span>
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
