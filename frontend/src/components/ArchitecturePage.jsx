import React from 'react';

const PIPELINE_STEPS = [
  {
    step: '01',
    title: 'Virtual-Thread TCP Ingress',
    detail: 'TcpServer accepts persistent binary length-prefixed connections on Java 25 virtual threads, validating frame bounds before buffer allocation.'
  },
  {
    step: '02',
    title: 'Per-Tenant Token Bucket',
    detail: 'TokenBucketRateLimiter enforces monotonic token refill per tenant so noisy burst tenants fail fast with RATE_LIMITED without touching origin capacity.'
  },
  {
    step: '03',
    title: 'Isolated LRU & Dual-TTL Lookup',
    detail: 'Each tenant owns a dedicated HashMap + doubly linked list guarded by an exclusive ReentrantLock. Entries transition from FRESH to STALE before HARD_EXPIRED.'
  },
  {
    step: '04',
    title: 'Async Refresh & Stale Fallback',
    detail: 'Under stale-while-revalidate, stale values return immediately while a bounded queue refreshes asynchronously with exponential failure backoff.'
  },
  {
    step: '05',
    title: 'Per-Key Singleflight Coalescing',
    detail: 'Overlapping misses on the same (tenantId, key) share one CompletableFuture leader outside cache locks; followers consume zero downstream permits.'
  },
  {
    step: '06',
    title: 'Tenant-First Origin Semaphores',
    detail: 'DownstreamConcurrencyLimiter acquires per-tenant permits before global permits under a shared timeout so one overloaded tenant cannot starve others.'
  }
];

/**
 * Clean architectural overview explaining SurgeShield's internal request pipeline and lifecycle.
 */
export default function ArchitecturePage({ onRunDemo }) {
  return (
    <div className="page-container">
      <div className="page-header">
        <div>
          <span className="eyebrow">System Design</span>
          <h2>How SurgeShield Works Internally</h2>
          <p className="page-lead">
            A single-node Java 25 caching layer built around predictable failure isolation rather than passive key-value lookup.
          </p>
        </div>
        <button type="button" className="primary-btn" onClick={onRunDemo}>
          Try Live Simulator
        </button>
      </div>

      <div className="pipeline-grid">
        {PIPELINE_STEPS.map((item) => (
          <article key={item.step} className="arch-card">
            <span className="arch-step">{item.step}</span>
            <h3>{item.title}</h3>
            <p>{item.detail}</p>
          </article>
        ))}
      </div>

      <div className="arch-split">
        <section className="surface-card">
          <h3>Freshness Lifecycle (Dual Deadlines)</h3>
          <p className="arch-copy">
            Conventional caches drop entries the instant TTL expires, turning downstream outages into instant total failures.
            SurgeShield decouples <strong>freshness TTL</strong> from <strong>hard retention</strong>:
          </p>
          <div className="lifecycle-flow">
            <div className="lc-node lc-fresh">
              <strong>FRESH</strong>
              <span>Returned directly (&lt;1ms)</span>
            </div>
            <span className="lc-arrow">→</span>
            <div className="lc-node lc-stale">
              <strong>STALE</strong>
              <span>Usable for async refresh or outage fallback</span>
            </div>
            <span className="lc-arrow">→</span>
            <div className="lc-node lc-expired">
              <strong>HARD EXPIRED</strong>
              <span>Evicted lazily &amp; swept; never served</span>
            </div>
          </div>
        </section>

        <section className="surface-card">
          <h3>Concurrency &amp; Isolation Guarantees</h3>
          <ul className="arch-list">
            <li><strong>Zero blocking I/O inside cache locks:</strong> Locks protect only O(1) map/list pointer updates.</li>
            <li><strong>Stale load protection:</strong> Authoritative writes or drops invalidate in-flight load tokens cleanly.</li>
            <li><strong>Lock-free metrics:</strong> Request counters use <code>LongAdder</code>; latency uses a fixed-memory log-linear histogram.</li>
            <li><strong>Public demo isolation:</strong> This web UI talks exclusively to an HTTP Demo API; TCP servers run strictly on loopback.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
