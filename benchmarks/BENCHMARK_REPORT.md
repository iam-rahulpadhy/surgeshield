# Reproducible benchmark report

These are measured results from the simplified implementation, not the previous V7/V8 files. The raw per-trial data is in `results.csv`; runtime details are in `environment.txt`. The comparison was run on the review environment with OpenJDK 21, not your machine or Java 25.

## Method

- Three recorded trials per scenario and mode; one unrecorded warm-up comparison per scenario. Mode order alternates across trials. Each mode creates a separate cache, TCP listener and synthetic loopback HTTP origin. A real HTTP warm-up request is excluded from measurements.
- 48 simultaneous TCP clients per mode. One request per client, except WARM: five sequential requests per client (240 total). Client sockets are connected and pinged before the barrier releases.
- Origin adds 40 ms of artificial delay. Cache freshness TTL is 30 seconds; stale retention is another 30 seconds. Expiry/outage scenarios seed the same stale entries in both modes; the conventional mode does not return stale data.
- SurgeShield global origin cap = 8, per-tenant cap = 4. NOISY sends 36 distinct keys from the busy tenant and 12 requests for a shared key from the normal tenant. The busy tenant gets 12 initial tokens, refilling at 1/second.
- Client latencies include the TCP round trip; successful-response percentiles use the exact nearest-rank method. Throughput counts successful client responses during the burst. Backend HTTP calls are counted by the origin, including background refresh work after clients finish. That drain time is recorded separately.

## Median of three trials

| Scenario | Mode | HTTP calls | Successful / attempted | Stale | Rejected | Peak origin ops | P99 success (ms) | Success ops/s | Drain (ms) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| STAMPEDE | baseline | 48 | 48 / 48 | 0 | 0 | 48 | 94.12 | 508.48 | 0.01 |
| STAMPEDE | shield | 1 | 48 / 48 | 0 | 0 | 1 | 95.91 | 497.58 | 0.01 |
| EXPIRY | baseline | 48 | 48 / 48 | 0 | 0 | 48 | 91.55 | 523.75 | 0.02 |
| EXPIRY | shield | 4 | 48 / 48 | 48 | 0 | 4 | 2.37 | 13282.10 | 89.09 |
| OUTAGE | baseline | 48 | 0 / 48 | 0 | 0 | 48 | — | 0.00 | 0.02 |
| OUTAGE | shield | 1 | 48 / 48 | 48 | 0 | 1 | 86.55 | 554.02 | 0.02 |
| NOISY | baseline | 48 | 48 / 48 | 0 | 0 | 48 | 87.32 | 548.45 | 0.01 |
| NOISY | shield | 5 | 16 / 48 | 0 | 32 | 5 | 85.25 | 187.54 | 0.02 |
| WARM | baseline | 0 | 240 / 240 | 0 | 0 | 0 | 1.59 | 45307.61 | 0.02 |
| WARM | shield | 0 | 240 / 240 | 0 | 0 | 0 | 1.00 | 69263.37 | 0.02 |

## Interpretation

- STAMPEDE: median origin calls 48 → 1, a 97.92% reduction. This is the cleanest same-key comparison. All successful-response and latency results must still be read in the context of the small, finite burst.
- EXPIRY: immediate stale responses trade freshness for lower response latency. With fail-fast permits, some refreshes may be skipped; this is not a guarantee that all expired keys have been refreshed. Background calls that were admitted are counted, rather than being cut off at the end of client timing.
- OUTAGE: baseline has no successful responses; its successful-response P99 is undefined, not zero. SurgeShield can serve the seeded stale value until the hard deadline. The origin is deliberately returning HTTP 503, not a real production outage.
- NOISY: lower backend request counts are partly caused by rejecting traffic. Do not present this as an unconditional throughput improvement. The browser/API includes per-tenant success and latency summaries.
- WARM: both modes should avoid upstream requests. The extra coordination and scheduling noise can make SurgeShield slower; these data do not establish negligible overhead.

## Limitations

This is a small controlled, loopback, closed-loop burst experiment on shared hardware, not a sustained load or distributed production capacity test. P99 with 48 samples is essentially the maximum. Short trial duration and JVM/OS scheduling affect timing; do not generalize the measured throughput to production. No memory or exact JVM-heap budget is claimed. Background throughput is excluded from client throughput but its backend work is counted. No comparison with Redis/Caffeine is claimed. The prior JMH figures were removed because they apply to a different implementation.

## Rerun

```bash
bash benchmarks/run-benchmarks.sh 48 3
```

The rerun writes `local-results.csv` and `local-environment.txt` without overwriting this report’s raw evidence. Use results from your actual environment for resume claims and label the workload.
