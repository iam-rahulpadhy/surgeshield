const $ = id => document.getElementById(id);
const descriptions = {
  STAMPEDE: 'Every client requests the same uncached key at once. The ordinary cache may issue duplicate backend calls; singleflight shares the in-progress fetch.',
  EXPIRY: 'Eight cached keys have become stale. The ordinary cache waits for fresh data. SurgeShield may return retained values immediately and attempt bounded background refreshes.',
  OUTAGE: 'The same stale key is requested while the synthetic backend returns HTTP 503. SurgeShield may serve the previous value within its retention window.',
  NOISY: 'Three quarters of clients request distinct missing keys for one tenant. The other tenant requests one shared key. SurgeShield can deliberately reject excess traffic to limit backend load.',
  WARM: 'Each client requests an already-fresh key five times. Both caches should avoid backend fetches; the experiment illustrates normal-path overhead.'
};
const format = x => x == null ? '—' : Number(x).toLocaleString(undefined, { maximumFractionDigits: 2 });
const ms = x => x == null ? '—' : `${format(x)} ms`;
function rows(id, metrics) {
  const target = $(id); target.replaceChildren();
  for (const values of metrics) {
    const row = document.createElement('tr');
    values.forEach((value, i) => { const cell = document.createElement(i === 0 ? 'th' : 'td'); if (i === 0) cell.scope = 'row'; cell.textContent = value; row.append(cell); });
    target.append(row);
  }
}
function reset() {
  $('base-fetches').textContent = '—'; $('shield-fetches').textContent = '—';
  $('base-bar').value = 0; $('shield-bar').value = 0; $('results').hidden = true;
}
function describe() { $('scenario-description').textContent = descriptions[$('scenario').value]; }
function show(data) {
  const b = data.baseline, s = data.shield;
  $('base-fetches').textContent = format(b.fetches); $('shield-fetches').textContent = format(s.fetches);
  const max = Math.max(1, b.fetches, s.fetches);
  $('base-bar').max = max; $('shield-bar').max = max; $('base-bar').value = b.fetches; $('shield-bar').value = s.fetches;
  const reduction = b.fetches === 0 ? null : (b.fetches - s.fetches) * 100 / b.fetches;
  $('result-headline').textContent = reduction == null ? 'No backend requests in the baseline; reduction is undefined.' :
    reduction >= 0 ? `${format(reduction)}% fewer backend HTTP calls in this run` : `${format(-reduction)}% more backend HTTP calls in this run`;
  $('result-context').textContent = `${data.clients} concurrent clients per mode · ${data.originDelayMs} ms simulated backend delay.`;
  $('success-values').textContent = `${b.successful}/${b.requests} → ${s.successful}/${s.requests}`;
  $('latency-values').textContent = `${ms(b.p99)} → ${ms(s.p99)}`;
  $('tradeoff-values').textContent = `${format(s.stale)} / ${format(s.rejected)}`;
  $('result-note').textContent = s.rejected > 0 ? 'SurgeShield deliberately rejected some requests to protect the backend.' : s.stale > 0 ? 'Some successful responses used retained stale data rather than fresh data.' : 'Both caches were tested with the same requested workload. Results vary between runs.';
  rows('details-results', [
    ['Successful responses', `${b.successful}/${b.requests}`, `${s.successful}/${s.requests}`], ['Failed responses', format(b.failed), format(s.failed)], ['Stale responses', format(b.stale), format(s.stale)], ['Rejected responses', format(b.rejected), format(s.rejected)], ['Peak origin concurrency', format(b.peakOrigin), format(s.peakOrigin)], ['Fresh cache hits', format(b.freshHits), format(s.freshHits)], ['Load results returned', format(b.loaded), format(s.loaded)],
    ['Joined in-flight fetch', format(b.coalesced), format(s.coalesced)], ['Origin attempts', format(b.attempts), format(s.attempts)],
    ['Successful ops/sec', format(b.throughput), format(s.throughput)], ['P50', ms(b.p50), ms(s.p50)], ['P95', ms(b.p95), ms(s.p95)],
    ['Client workload duration', ms(b.clientMs), ms(s.clientMs)], ['Post-client refresh drain', ms(b.drainMs), ms(s.drainMs)]
  ]);
  const tenants = $('tenant-results'); tenants.replaceChildren();
  for (const name of Object.keys(b.tenants)) {
    const p = document.createElement('p'); p.className = 'description';
    const x = b.tenants[name], y = s.tenants[name];
    p.textContent = `Tenant ${name}: conventional ${x.successful}/${x.requests} successful, P99 ${ms(x.p99)}; SurgeShield ${y.successful}/${y.requests} successful, P99 ${ms(y.p99)}; ${y.rejected} rejected by SurgeShield.`;
    tenants.append(p);
  }
  $('results').hidden = false;
}
for (const id of ['scenario','clients']) $(id).addEventListener('change', () => { describe(); reset(); $('status').className = 'status'; $('status').textContent = 'Ready. Run the selected workload. Diagrams are illustrative.'; $('button-text').textContent = 'Run simulation'; });
$('controls').addEventListener('submit', async event => {
  event.preventDefault(); reset();
  for (const id of ['run','scenario','clients']) $(id).disabled = true;
  $('status').className = 'status'; $('status').textContent = 'Running both experiments…'; $('button-text').textContent = 'Running…'; $('comparison').classList.add('running');
  try {
    const response = await fetch(`/api/simulate?scenario=${$('scenario').value}&clients=${$('clients').value}`, {
      method: 'POST', headers: { 'X-SurgeShield-Demo': '1' }
    });
    if (!response.ok) throw new Error(await response.text());
    show(await response.json()); $('status').textContent = 'Complete. All numbers are measured in this run; the diagrams are illustrative.';
  } catch (error) { $('status').className = 'status error'; $('status').textContent = `Simulation failed: ${error.message}`; }
  finally { for (const id of ['run','scenario','clients']) $(id).disabled = false; $('button-text').textContent = 'Run again'; $('comparison').classList.remove('running'); }
});
describe();
