# SurgeShield Benchmark Report

This report presents reproducible JMH microbenchmarks and end-to-end TCP load-test measurements comparing a **Conventional LRU** baseline against **intermediate feature subsets** and **Full SurgeShield**. Every number below was directly measured on the current workspace build using [`benchmarks/run-benchmarks.sh`](file:///home/rahul/projects/surgeshield/benchmarks/run-benchmarks.sh).

## 1. Environment & System Under Test

Measured metadata recorded in [`benchmarks/results/benchmark-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.json) and [`benchmarks/results/jmh-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/jmh-results.json):

| Property | Measured Value |
|---|---|
| Run Timestamp (UTC) | `2026-12-14T18:54:50Z` |
| OS / Kernel | `Linux 6.6.87.2-microsoft-standard-wsl2` (`amd64`) |
| Available Processors | `16` (`availableProcessors=16`) |
| Java Runtime | OpenJDK `25.0.2` (`25.0.2+10-LTS`, 64-Bit Server VM) |
| Max JVM Heap | `2,053,111,808` bytes (~1.91 GiB) |
| Network Path (End-to-End) | `SurgeShieldClient` -> `TcpServer` (virtual threads, loopback `127.0.0.1`) -> `CacheCoordinator` -> `HttpOriginLoader` (`HTTP/1.1`) -> `SimulatedOriginServer` |
| Raw Result Artifacts | [`benchmark-results.csv`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.csv), [`benchmark-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.json), [`jmh-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/jmh-results.json) |

## 2. Benchmark Methodology

1. **Comparable Baseline Construction:** All modes (`Conventional LRU`, `LRU + Singleflight`, `Singleflight + Bounded Concurrency`, and `Full SurgeShield`) execute through the identical TCP framing server, `CacheEngine`, `HttpOriginLoader`, and `SimulatedOriginServer`. `CoordinatorConfig` toggles `singleflightEnabled` and `downstreamConcurrencyLimitEnabled`, and scenarios vary `TenantResiliencePolicy` and `RateLimitPolicy` cleanly without changing networking or serialization paths. Note that `Conventional LRU` caches overlapping origin loads legitimately as soon as responses return (`TenantCache` supports concurrent active load tokens per key rather than cancelling overlapping cold-miss cache writes).
2. **JVM Warm-Up & Multiple Trials:** Every end-to-end scenario executes **1 full warm-up trial** followed by **3 measured trials**, reporting arithmetic means, standard deviation across trials, and P99 min/max ranges. JMH microbenchmarks execute **1 fork**, **3 warm-up iterations (500 ms)**, and **5 measurement iterations (700 ms)** in `Mode.AverageTime` (`ns/op`).
3. **Individual Monotonic Request Latencies:** Each client operation measures its own elapsed duration via `System.nanoTime()` and records it into a bounded log-linear histogram (`BoundedLatencyHistogram`) covering mean, P50, P95, P99, and max latency separately from `totalRequests / wallSeconds` (attempted throughput) and `successfulResponses / wallSeconds` (successful throughput). Success P99 and rejection P99 (`RATE_LIMITED` / `OVERLOADED`) are tracked independently.
4. **End-to-End Network Scope:** All end-to-end latencies include TCP client serialization, virtual-thread dispatch, coordination logic, HTTP/1.1 origin round-trips, and simulated backend sleep latency.
5. **Load-Generation Model & Limitations:** End-to-end clients use persistent loopback connections in a **closed-loop** concurrency model (each virtual thread awaits one response before issuing the next request). Consequently, under server or origin stalls, client request rate slows with response latency (**coordinated omission**), so extreme tail delays bound issuance rate compared to an open-loop arrival generator. Running client, cache server, and simulated origin on one WSL2 host also shares loopback scheduling and memory bandwidth. Note that `SimulatedOriginServer` uses daemon platform workers (`Executors.newCachedThreadPool`) so artificial origin `Thread.sleep(...)` delays do not contend with SurgeShield's JVM virtual-thread `DelayScheduler`.

### Reproducible Execution Commands

Run the full end-to-end suite and JMH microbenchmarks:

```bash
./benchmarks/run-benchmarks.sh benchmarks/results
```

Or run each phase explicitly:

```bash
mvn -q test-compile
mvn -q exec:java -Dexec.mainClass="com.rahulreigns.surgeshield.benchmark.SurgeShieldBenchmarkRunner" -Dexec.args="benchmarks/results"
mvn -q exec:exec -Dexec.executable="java" -Dexec.classpathScope=test -Dexec.args="-cp %classpath com.rahulreigns.surgeshield.benchmark.CacheMicrobenchmark benchmarks/results/jmh-results.json"
```

---

## 3. Isolated JMH Microbenchmark Results (`CacheMicrobenchmark`)

All results in `ns/op` (`Mode.AverageTime`, lower is faster), measured purely in-memory without TCP or HTTP I/O:

| Benchmark | Threads | Score (`ns/op`) | 99.9% CI Error (`± ns/op`) | Sample Range (`min .. max`) | What It Measures |
|---|---:|---:|---:|---|---|
| `cacheEngineGetHit_1Thread` | 1 | `51.19` | `± 3.28` | `49.89 .. 52.25` | Single-threaded `CacheEngine.get` (`ReentrantLock` + `HashMap` lookup + doubly-linked-list LRU promotion + expiration check) |
| `cacheEnginePutOverwrite_1Thread` | 1 | `67.73` | `± 6.10` | `65.78 .. 69.64` | Single-threaded overwrite of existing cached entry with defensive payload copy |
| `cacheEngineGetHit_8Threads` | 8 | `1,301.14` | `± 217.73` | `1,210.92 .. 1,354.83` | 8 threads contending on the same single-tenant `ReentrantLock` |
| `boundedHistogramRecord_8Threads` | 8 | `318.29` | `± 12.55` | `314.83 .. 322.55` | 8-thread concurrent latency bucket recording (`LongAdder` cells + `AtomicLong` max CAS) |
| `rateLimiterTryAcquire_8Threads` | 8 | `650.55` | `± 22.04` | `645.01 .. 658.97` | 8-thread token-bucket refill + lock-protected token consumption on the same tenant |
| `coordinatorBaselineHit_8Threads` | 8 | `4,164.22` | `± 966.72` | `3,844.40 .. 4,396.53` | Full `CacheCoordinator.get` hot hit path (singleflight/limits disabled) including metrics recording |
| `coordinatorFullSurgeShieldHit_8Threads` | 8 | `3,966.98` | `± 594.40` | `3,813.77 .. 4,223.67` | Full `CacheCoordinator.get` hot hit path with rate limiter + full resilience checks enabled |

**Microbenchmark Takeaways:**
- Uncontended single-threaded LRU lookup executes in **51.19 ns/op**, and overwrite in **67.73 ns/op**.
- Under 8 threads targeting the same tenant (`cacheEngineGetHit_8Threads`), latency increases from 51.2 ns to **1,301.1 ns** because every `GET` promotes the entry in the doubly linked list under the tenant's exclusive `ReentrantLock`. Multi-tenant workloads scale independently across tenant locks, whereas single-hot-tenant reads are serialized by lock handover.
- Adding full SurgeShield rate limiting and resilience policy checks (`coordinatorFullSurgeShieldHit_8Threads`: **3,967.0 ns**) falls cleanly inside the baseline confidence interval (`coordinatorBaselineHit_8Threads`: **4,164.2 ns**), showing negligible fast-path overhead.

---

## 4. End-to-End Benchmark Scenarios

Backend Request Reduction formula: `(baseline_fetches - target_fetches) / baseline_fetches * 100`.

### Scenario A — Hot-Key Cache Stampede

*Workload:* `120` concurrent clients simultaneously requesting 1 missing key (`1024 B` payload, `40 ms` origin latency, `3` trials).

| Mode | Origin Fetches (`mean ± stddev`) | Backend Reduction | Coalesced Requests | Peak Origin Concurrency | Successful Throughput (`ops/s`) | Mean Latency (`ms`) | P99 Latency (`ms`) | P99 Range (`min..max`) | Availability |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `120.0 ± 0.0` | — | `0.0` | `120.0` | `1,591.5 ± 244.6` | `62.53` | `71.78` | `63.96 .. 85.32` | `100.0%` |
| LRU + Singleflight | `1.0 ± 0.0` | **99.17%** | `119.0` | `1.0` | `2,235.3 ± 211.7` | `49.94` | `51.16` | `47.19 .. 57.67` | `100.0%` |
| Singleflight + Bounded Concurrency | `1.0 ± 0.0` | **99.17%** | `119.0` | `1.0` | `2,261.1 ± 43.1` | `48.64` | `49.71` | `49.28 .. 50.56` | `100.0%` |
| **Full SurgeShield** | **`1.0 ± 0.0`** | **99.17%** | **`119.0`** | **`1.0`** | **`2,480.1 ± 113.6`** | **`46.51`** | **`47.11`** | `45.09 .. 49.28` | **`100.0%`** |

**Analysis:** On a 120-client cold stampede, Conventional LRU sends all 120 identical requests to the origin simultaneously (peak origin concurrency = `120`), increasing queueing latency (P99 `71.78 ms`). Singleflight collapses all 120 clients onto **1** origin leader and **119** followers (**99.17% backend reduction**), dropping P99 to `47.11–51.16 ms` and boosting throughput by **1.56x**. Adding downstream concurrency limits adds no latency penalty because followers wait on the shared `CompletableFuture` without consuming permits.

---

### Scenario B — Simultaneous Cache Expiration

*Workload:* `90` concurrent clients each issuing `6` requests (`540` total ops) across `30` simultaneously expired popular keys (`1024 B` payload, `40 ms` origin latency, global & tenant origin limit `8`, permit timeout `80 ms`, `3` trials).

| Mode | Origin Fetches (`mean ± stddev`) | Backend Reduction | Coalesced | Peak Origin Concurrency | Successful Throughput (`ops/s`) | Attempted Throughput (`ops/s`) | Mean Latency (`ms`) | P99 Latency (`ms`) | Availability / Rejections |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| Conventional LRU | `128.3 ± 4.7` | — | `0.0` | `90.0` | `5,074.6 ± 220.3` | `5,074.6` | `13.29` | `65.70` | `100.0%` avail, `0.0%` rej |
| LRU + Singleflight | `30.0 ± 0.0` | **76.62%** | `129.7` | `30.0` | `9,321.0 ± 875.6` | `9,321.0` | `9.32` | `54.88` | `100.0%` avail, `0.0%` rej |
| Singleflight + Bounded Concurrency | `40.0 ± 2.0` | **68.83%** | `258.0` | **`8.0`** | `1,531.0 ± 113.0` | `1,698.4` | `32.99` | `89.86` | `90.2%` avail, **`9.8%` rejected** (`53.0` `OVERLOADED`, rej P99 `81.79 ms`) |
| **Full SurgeShield** *(stale-while-revalidate enabled)* | **`8.0 ± 0.0`** | **93.77%** | `0.0` | **`8.0`** | **`43,257.7 ± 4,808.1`** | `43,257.7` | **`1.30`** | **`8.52`** | **`100.0%` avail** (`540` `STALE_OK`), `0.0%` rej |

**Analysis:**
- Even with proper caching on wave 1 completion, **Conventional LRU** experiences **128.3** redundant fetches (`4.3x` the 30 expired keys) with a `90`-connection origin spike because concurrent initial misses race before entries repopulate.
- **Singleflight alone** eliminates every duplicate miss down to **exactly `30.0` fetches** (`76.62%` reduction) and lifts throughput `1.84x` (`9,321 ops/s`), though all `30` distinct missing keys still hit the origin simultaneously.
- **Singleflight + Bounded Concurrency** caps peak downstream load strictly at **`8.0`** concurrent requests. Because 30 unique misses at `40 ms` require ~160 ms of serialized origin time at concurrency 8 while `permitAcquireTimeout` is `80 ms`, callers exceeding the wait budget fail fast with `OVERLOADED` (`9.8%` rejected, rejection P99 = `81.79 ms`).
- **Full SurgeShield** resolves this trade-off with `stale-while-revalidate`: all `540` requests receive retained stale values immediately (`P50 = 0.797 ms`, `P99 = 8.52 ms`, **`43,258 ops/s`** — **8.52x** faster than Conventional LRU) while bounded background refreshes stay within the `8`-permit ceiling (`0.0%` rejections). *(Note: `meanOriginFetchAttempts = 8.0` and `coalesced = 0.0` reflect that clients finished all 540 fast `STALE_OK` ops while 8 asynchronous background refresh tasks were executing before server shutdown.)*

---

### Scenario C — Downstream Outage (Before vs. After Hard Expiration)

*Workload:* `24` concurrent clients looping over `10` keys for `350 ms` while origin returns HTTP `503` (`10 ms` latency, `512 B` payload, `90 ms` fresh TTL, `650 ms` stale retention, `10` max concurrency for SurgeShield, `3` trials).

#### C1: Within Stale Retention Window (`120 ms` elapsed before load phase)

| Mode | Origin Fetches | Coalesced | Peak Origin Conc. | Successful Throughput (`ops/s`) | Attempted Throughput (`ops/s`) | Availability | Stale Responses | Failed Responses | P99 Latency (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `751.3 ± 9.0` | `0.0` | `24.0` | `0.0` | `2,085.3` | **`0.0%`** | `0.0` | `751.3` | `21.50` |
| **Full SurgeShield** | **`135.7 ± 11.9`** | `607.0` | **`10.0`** | **`2,069.3 ± 43.0`** | `2,069.3` | **`100.0%`** | **`742.7`** | **`0.0`** | **`17.91`** |

#### C2: After Hard Expiration (`800 ms` elapsed > `90 ms + 650 ms` hard TTL)

| Mode | Origin Fetches | Coalesced | Peak Origin Conc. | Successful Throughput (`ops/s`) | Attempted Throughput (`ops/s`) | Availability | Stale Responses | Failed Responses | P99 Latency (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `764.0 ± 16.7` | `0.0` | `24.0` | `0.0` | `2,121.5` | `0.0%` | `0.0` | `764.0` | `18.79` |
| **Full SurgeShield** | **`139.3 ± 19.6`** | `602.0` | **`10.0`** | `0.0` | `2,052.3` | **`0.0%`** | **`0.0`** | `741.3` | `15.29` |

**Analysis:** During C1, Conventional LRU suffers **0.0% availability** and sends `751.3` requests (peak concurrency `24`) to a failing origin. Full SurgeShield delivers **100.0% availability** via `stale-if-error` (`742.7` `STALE_OK` responses) while singleflight coalescing (`607.0`) and bounded concurrency (`10`) cut upstream `503` probes by **81.94%**. In C2, once the hard retention window expires, SurgeShield **strictly refuses to serve expired data** (`0.0` stale responses, `0.0%` availability) while still shielding the broken backend from duplicate probes (`139.3` vs. `764.0`).

---

### Scenario D — Multi-Tenant Contention ("Noisy Neighbor")

*Workload:* `3` normal tenants (`6` clients x `30` ops = `180` ops each, `90%` warm hits) sharing the server with `1` noisy surge tenant (`28` clients x `120` ops = `3,360` ops across `200` uncached keys, `25 ms` origin, `512 B`, `3` trials). SurgeShield grants `normal-1..3` token buckets (`cap=300`, `1000/s`) while throttling `noisy` (`cap=12`, `60/s`), with `globalMaxConcurrentFetches=12` and `defaultTenantMaxConcurrentFetches=6`.

| Mode | Origin Fetches | Coalesced | Peak Origin Conc. | Attempted Throughput (`ops/s`) | Successful Throughput (`ops/s`) | Rejection Rate | Global P99 (`ms`) | Rejection P99 (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `3,345.3 ± 4.2` | `0.0` | `46.0` | `1,188.7` | `1,188.7 ± 4.0` | `0.0%` | `36.00` | — |
| **Full SurgeShield** | **`42.3 ± 14.0`** (**-98.73%**) | `30.0` | **`9.0`** | `8,626.6` | `1,261.2 ± 945.7` | `85.2%` (`3,322` rate-limited) | `26.74` | **`0.759`** |

#### Per-Tenant Breakdown (Final Trial Snapshot from JSON)

| Tenant | Conventional LRU: Ok / Total | Conv. P50 / P99 (`ms`) | Conv. Succ. Tput (`ops/s`) | SurgeShield: Ok / Total (Rate-Limited) | SurgeShield P50 / P99 (`ms`) | SurgeShield Succ. Tput (`ops/s`) |
|---|---:|---:|---:|---:|---:|---:|
| `normal-1` | `180 / 180` | `0.541 / 38.80` | `54.9` | **`180 / 180` (0 limited)** | **`0.160` / `27.79`** | **`750.2`** |
| `normal-2` | `180 / 180` | `0.500 / 38.80` | `54.9` | **`180 / 180` (0 limited)** | **`0.160` / `26.65`** | **`750.2`** |
| `normal-3` | `180 / 180` | `0.483 / 38.80` | `54.9` | **`180 / 180` (0 limited)** | **`0.176` / `26.74`** | **`750.2`** |
| `noisy` | `3,360 / 3,360` | `26.74 / 34.60` | `1,025.3` | `22 / 3,360` (`3,338` limited, `0` overloaded) | `0.100 / 0.770` (`max 61.31`) | `91.7` |

**Analysis:** Under Conventional LRU, the noisy tenant drives **`3,345.3` origin fetches** (all 46 clients active downstream, evicting `noisy`'s 64-slot cache repeatedly across 200 keys). Under SurgeShield, token-bucket ingress throttling drops excess surge requests in sub-millisecond time (`rejection P99 = 0.759 ms`), shrinking origin fetches by **98.73%** (`3,345.3 -> 42.3`) and capping peak origin concurrency at `9.0`. All 3 normal tenants preserve **100% completion (`180 / 180`)**, cut median latency by **~3x** (`0.160–0.176 ms` vs. `0.483–0.541 ms`), cut normal P99 from `38.80 ms` to `26.65–27.79 ms`, and finish **13.7x faster** over shared wall-clock time (`750.2 ops/s` vs. `54.9 ops/s`).

---

### Scenario E — Steady-State Overhead & Scaling

*Workload:* `350` ops per client across `200` hot keys (`5 ms` origin latency when misses occur, `3` trials).

| Case | Mode | Origin Fetches | Coalesced | Successful Throughput (`ops/s`) | Mean Latency (`ms`) | P50 (`ms`) | P95 (`ms`) | P99 (`ms`) | Max (`ms`) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **E1** (`100%` hit, `32c`, `256B`) | Conventional LRU | `0.0` | `0.0` | `283,582.7 ± 62,666.4` | `0.106` | `0.087` | `0.232` | `0.343` | `1.826` |
| **E1** (`100%` hit, `32c`, `256B`) | Full SurgeShield | `0.0` | `0.0` | `254,171.3 ± 29,037.0` | `0.110` | `0.090` | `0.212` | `0.653` | `3.484` |
| **E2** (`90%` hit, `32c`, `256B`) | Conventional LRU | `38.3 ± 4.0` | `0.0` | `263,970.5 ± 23,938.9` | `0.101` | `0.060` | `0.160` | `0.277` | `9.703` |
| **E2** (`90%` hit, `32c`, `256B`) | **Full SurgeShield** | **`25.0 ± 0.0`** | `31.3` | `261,544.6 ± 25,690.8` | `0.112` | `0.066` | `0.176` | `0.442` | `12.243` |
| **E3** (`100%` hit, `32c`, `16KB`) | Conventional LRU | `0.0` | `0.0` | `165,401.7 ± 13,568.6` | `0.175` | `0.118` | `0.330` | `1.737` | `7.292` |
| **E3** (`100%` hit, `32c`, `16KB`) | Full SurgeShield | `0.0` | `0.0` | `166,038.2 ± 19,592.1` | `0.181` | `0.143` | `0.374` | `0.694` | `3.801` |
| **E4** (`100%` hit, `64c`, `256B`) | Conventional LRU | `0.0` | `0.0` | `556,287.7 ± 47,600.1` | `0.090` | `0.080` | `0.173` | `0.264` | `5.910` |
| **E4** (`100%` hit, `64c`, `256B`) | Full SurgeShield | `0.0` | `0.0` | `528,940.5 ± 11,270.1` | `0.098` | `0.083` | `0.187` | `0.287` | `5.879` |

**Analysis:**
- Across steady-state workloads (`E1`, `E2`, `E3`, `E4`), both engines sustain ~`165k–556k ops/s` with median latency under `0.15 ms` (`P99 < 1.8 ms`).
- Under high 64-client throughput (`E4`), SurgeShield's token bucket and policy checks incur a modest **~4.9% throughput delta** (`528,941` vs `556,288 ops/s`, P99 `0.287 ms` vs `0.264 ms`), demonstrating minimal steady-state overhead for always-on resilience.
- In `E2` (initial 25 cold keys warm up within the first ~5ms), SurgeShield reduces initial origin fetches by **34.8%** (`25.0` exact key fetches vs `38.3`) and halves peak origin concurrency (`16` vs `32`) without degrading steady throughput (~`261.5k ops/s`).

---

## 5. Bottlenecks, Concurrency Insights & Trade-Offs

1. **Per-Tenant Exclusive `ReentrantLock` for LRU Promotion (`1,301 ns/op` at 8 threads vs. `51.2 ns/op` at 1 thread):** Even on read hits, strict LRU ordering mutates the doubly linked list, forcing per-tenant serialization. Multi-tenant workloads scale across independent tenant locks, whereas single-tenant read-heavy deployments beyond ~500k ops/s could later trade strict LRU for sampled/striped eviction.
2. **Closed-Loop Token Bucket & Rejection Latency vs. Availability:** Under noisy-neighbor surges (Scenario D), fast token-bucket rejection (`rejection P99 = 0.759 ms`) isolates healthy tenants (`normal-1..3` 100% completion, 3x lower P50) while shedding excess `noisy` requests (`85.2%` overall rejection rate).
3. **Bounded Concurrency Without Stale Data (`Scenario B`):** Capping downstream permits without stale-while-revalidate protects origins (`peak = 8`) at the cost of `OVERLOADED` rejections (`9.8%`) when distinct misses exceed `globalMaxConcurrentFetches * (permitTimeout / originLatency)`. Enabling `stale-while-revalidate` restores `100%` availability and cuts P99 to `8.52 ms`.
4. **Defensive Value Copies & Framing Allocation:** Copying payloads on read/write prevents mutation bugs across concurrent callers, shifting large-payload (`16 KB`, `E3`) throughput toward memory copy and loopback socket bandwidth (~`166k ops/s` vs `~529–556k ops/s` at `256 B`).
5. **JDK 25 `DelayScheduler` Under Heavy Virtual-Thread Sleep Churn:** During benchmark bring-up, running `SimulatedOriginServer` on `Executors.newVirtualThreadPerTaskExecutor()` alongside high-frequency virtual-thread socket timeouts triggered occasional delayed wakeups on `Thread.sleep(...)` inside the mock server. Moving `SimulatedOriginServer` (test simulator) onto daemon platform threads eliminated these simulator artifacts.
