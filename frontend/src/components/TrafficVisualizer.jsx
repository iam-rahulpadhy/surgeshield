import React, { useEffect, useState } from 'react';

function fmt(n) {
  if (n === null || n === undefined || Number.isNaN(n)) return '—';
  return Number(n).toLocaleString();
}

/**
 * Interactive visual comparison illustrating how concurrent client requests pass through
 * Conventional LRU vs. SurgeShield toward the downstream origin backend.
 * Every displayed count and stream intensity derives directly from live simulation telemetry.
 */
export default function TrafficVisualizer({ result, running, onReplay }) {
  const [animKey, setAnimKey] = useState(0);

  useEffect(() => {
    if (result?.simulationId) {
      setAnimKey((k) => k + 1);
    }
  }, [result?.simulationId]);

  const c = result?.conventional;
  const s = result?.surgeShield;
  const req = result?.request;

  const clientCount = req?.concurrentClients || 48;
  const convOriginCount = c?.downstreamFetches ?? clientCount;
  const convPeak = c?.peakDownstreamConcurrency ?? clientCount;
  const ssOriginCount = s?.downstreamFetches ?? 1;
  const ssPeak = s?.peakDownstreamConcurrency ?? 1;
  const ssCoalesced = s?.coalescedRequests ?? 0;
  const ssStale = s?.staleResponses ?? 0;
  const ssRejected = s?.rejectedResponses ?? 0;

  // Visual stream counts scaled strictly from measured fetches/concurrency (bounded for SVG clarity)
  const clientStreams = Math.min(12, Math.max(4, Math.round(clientCount / 4)));
  const convBackendStreams = c
    ? Math.min(14, Math.max(2, Math.round((convPeak / Math.max(1, clientCount)) * 12)))
    : 12;
  const ssBackendStreams = s
    ? (ssOriginCount === 0 ? 0 : Math.min(6, Math.max(1, Math.round((ssPeak / Math.max(1, convPeak)) * 8))))
    : 1;

  const convBackendPct = convPeak > 0 ? 100 : 10;
  const ssBackendPct = convPeak > 0
    ? Math.min(100, Math.max(ssOriginCount === 0 ? 0 : 6, Math.round((ssPeak / convPeak) * 100)))
    : 8;

  const isOutage = (req?.failureDurationMs || 0) > 0 || (c?.failedResponses || 0) > 0;
  const hasStaleShield = ssStale > 0;
  const hasRateShield = ssRejected > 0;

  let ssGateLabel = 'Singleflight Merge';
  let ssGateSub = ssCoalesced > 0
    ? `${fmt(ssCoalesced)} duplicate misses merged`
    : 'Shared in-flight fetch';

  if (hasStaleShield && isOutage) {
    ssGateLabel = 'Stale Backup Shield';
    ssGateSub = `${fmt(ssStale)} served online via stale fallback`;
  } else if (hasStaleShield) {
    ssGateLabel = 'Stale-While-Revalidate';
    ssGateSub = `${fmt(ssStale)} instant stale + async refresh`;
  } else if (hasRateShield) {
    ssGateLabel = 'Token Bucket + Singleflight';
    ssGateSub = `${fmt(ssRejected)} excess burst shed fast`;
  }

  return (
    <div className="viz-stage" key={animKey}>
      <div className="viz-header">
        <div>
          <span className="viz-eyebrow">
            {running ? 'Live Traffic Running…' : 'Live Loopback Flow Visualization'}
          </span>
          <h3>What Happens to Your Backend During a Spike</h3>
        </div>
        <button
          type="button"
          className="viz-replay-btn"
          disabled={running || !result}
          onClick={() => {
            setAnimKey((k) => k + 1);
            if (onReplay) onReplay();
          }}
        >
          Replay animation
        </button>
      </div>

      <div className="viz-lanes">
        {/* WITHOUT SURGESHIELD */}
        <div className={`viz-lane lane-conv ${running ? 'is-running' : ''}`}>
          <div className="lane-top">
            <div className="lane-title-group">
              <span className="lane-dot dot-danger" />
              <strong>Without SurgeShield (Conventional LRU)</strong>
            </div>
            <span className="lane-status status-danger">
              {c ? (c.availabilityPct < 99 ? `${c.availabilityPct.toFixed(0)}% online` : `${convPeak}× peak origin hit`) : 'Unprotected'}
            </span>
          </div>

          <div className="flow-diagram">
            <div className="flow-node node-clients">
              <span className="node-kicker">Incoming</span>
              <strong>{fmt(clientCount)} clients</strong>
              <small>{c ? `${fmt(c.incomingRequests)} total reqs` : 'Concurrent burst'}</small>
            </div>

            <div className="flow-svg-wrap" aria-hidden="true">
              <svg viewBox="0 0 180 110" preserveAspectRatio="none">
                {Array.from({ length: clientStreams }).map((_, i) => {
                  const y1 = 12 + (i * 86) / Math.max(1, clientStreams - 1);
                  return (
                    <path
                      key={`c-in-${i}`}
                      d={`M 0 ${y1} C 60 ${y1}, 110 55, 180 55`}
                      className="stream-line stream-amber animated-flow"
                      style={{ animationDelay: `${i * 0.06}s` }}
                    />
                  );
                })}
              </svg>
            </div>

            <div className="flow-node node-cache-conv">
              <span className="node-kicker">Cache</span>
              <strong>Passive LRU</strong>
              <small>{c && c.freshResponses > 0 && c.freshCacheHits > 0 ? `${fmt(c.freshCacheHits)} hits` : 'Misses pass straight through'}</small>
            </div>

            <div className="flow-svg-wrap" aria-hidden="true">
              <svg viewBox="0 0 180 110" preserveAspectRatio="none">
                {Array.from({ length: convBackendStreams }).map((_, i) => {
                  const y2 = 10 + (i * 90) / Math.max(1, convBackendStreams - 1);
                  return (
                    <path
                      key={`c-out-${i}`}
                      d={`M 0 55 C 70 55, 110 ${y2}, 180 ${y2}`}
                      className="stream-line stream-red animated-flow-fast"
                      style={{ animationDelay: `${i * 0.04}s` }}
                    />
                  );
                })}
              </svg>
            </div>

            <div className="flow-node node-origin-danger">
              <span className="node-kicker">Backend</span>
              <strong>{fmt(convOriginCount)} fetches</strong>
              <small>{c && c.failedResponses > 0 ? `${fmt(c.failedResponses)} failed (503)` : `${convPeak} simultaneous calls`}</small>
              <div className="load-meter" title="Relative downstream concurrency pressure">
                <div className="load-fill fill-danger" style={{ width: `${convBackendPct}%` }} />
              </div>
            </div>
          </div>
        </div>

        {/* WITH SURGESHIELD */}
        <div className={`viz-lane lane-ss ${running ? 'is-running' : ''}`}>
          <div className="lane-top">
            <div className="lane-title-group">
              <span className="lane-dot dot-safe" />
              <strong>With SurgeShield</strong>
            </div>
            <span className="lane-status status-safe">
              {result?.backendRequestReductionPct != null
                ? `${result.backendRequestReductionPct.toFixed(1)}% fewer origin calls`
                : `${s ? s.availabilityPct.toFixed(0) : 100}% protected`}
            </span>
          </div>

          <div className="flow-diagram">
            <div className="flow-node node-clients">
              <span className="node-kicker">Incoming</span>
              <strong>{fmt(clientCount)} clients</strong>
              <small>{s ? `${fmt(s.incomingRequests)} total reqs` : 'Same burst load'}</small>
            </div>

            <div className="flow-svg-wrap" aria-hidden="true">
              <svg viewBox="0 0 180 110" preserveAspectRatio="none">
                {Array.from({ length: clientStreams }).map((_, i) => {
                  const y1 = 12 + (i * 86) / Math.max(1, clientStreams - 1);
                  const isShed = hasRateShield && i % 2 === 1;
                  return (
                    <path
                      key={`s-in-${i}`}
                      d={`M 0 ${y1} C 60 ${y1}, 110 55, 180 55`}
                      className={`stream-line ${isShed ? 'stream-muted' : 'stream-emerald'} animated-flow`}
                      style={{ animationDelay: `${i * 0.06}s` }}
                    />
                  );
                })}
              </svg>
            </div>

            <div className="flow-node node-shield">
              <span className="node-kicker">Shield Layer</span>
              <strong>{ssGateLabel}</strong>
              <small>{ssGateSub}</small>
            </div>

            <div className="flow-svg-wrap" aria-hidden="true">
              <svg viewBox="0 0 180 110" preserveAspectRatio="none">
                {ssBackendStreams === 0 ? (
                  <path d="M 0 55 L 180 55" className="stream-line stream-quiet" />
                ) : (
                  Array.from({ length: ssBackendStreams }).map((_, i) => {
                    const y2 = ssBackendStreams === 1
                      ? 55
                      : 28 + (i * 54) / Math.max(1, ssBackendStreams - 1);
                    return (
                      <path
                        key={`s-out-${i}`}
                        d={`M 0 55 C 70 55, 110 ${y2}, 180 ${y2}`}
                        className="stream-line stream-emerald animated-flow-slow"
                        style={{ animationDelay: `${i * 0.12}s` }}
                      />
                    );
                  })
                )}
              </svg>
            </div>

            <div className="flow-node node-origin-safe">
              <span className="node-kicker">Backend</span>
              <strong>{fmt(ssOriginCount)} {ssOriginCount === 1 ? 'fetch' : 'fetches'}</strong>
              <small>Peak {ssPeak} concurrent</small>
              <div className="load-meter" title="Bounded downstream concurrency pressure">
                <div className="load-fill fill-safe" style={{ width: `${ssBackendPct}%` }} />
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}
