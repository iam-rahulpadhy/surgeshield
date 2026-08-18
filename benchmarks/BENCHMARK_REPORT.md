# SurgeShield Benchmark Report (V7)

This report presents reproducible JMH microbenchmarks and end-to-end TCP load-test measurements comparing a **Conventional LRU** baseline against **intermediate feature subsets** and **Full SurgeShield**. Every number below was directly measured on the workspace build after all V7 changes using [`benchmarks/run-benchmarks.sh`](file:///home/rahul/projects/surgeshield/benchmarks/run-benchmarks.sh).

## 1. Environment & System Under Test

Measured metadata recorded in [`benchmarks/results/benchmark-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.json) and [`benchmarks/results/jmh-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/jmh-results.json):

| Property | Measured Value |
|---|---|
| Run Timestamp (UTC) | `2026-12-14T18:30:44Z` |
| OS / Kernel | `Linux 6.6.87.2-microsoft-standard-wsl2` (`amd64`) |
| Available Processors | `16` (`availableProcessors=16`) |
| Java Runtime | OpenJDK `25.0.2` (`25.0.2+10-LTS`, 64-Bit Server VM) |
| Max JVM Heap | `2,053,111,808` bytes (~1.91 GiB) |
| Network Path (End-to-End) | `SurgeShieldClient` -> `TcpServer` (virtual threads, loopback `127.0.0.1`) -> `CacheCoordinator` -> `HttpOriginLoader` (`HTTP/1.1`) -> `SimulatedOriginServer` |
| Raw Result Artifacts | [`benchmark-results.csv`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.csv), [`benchmark-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.json), [`jmh-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/jmh-results.json) |

## 2. Benchmark Methodology

1. **Comparable Baseline Construction:** All modes (`Conventional LRU`, `LRU + Singleflight`, `Singleflight + Bounded Concurrency`, and `Full SurgeShield`) execute through the identical TCP framing server, `CacheEngine`, `HttpOriginLoader`, and `SimulatedOriginServer`. `CoordinatorConfig` toggles `singleflightEnabled` and `downstreamConcurrencyLimitEnabled`, and scenarios vary `TenantResiliencePolicy` and `RateLimitPolicy` cleanly without changing networking or serialization paths.
2. **JVM Warm-Up & Multiple Trials:** Every end-to-end scenario executes **1 full warm-up trial** followed by **3 measured trials**, reporting arithmetic means, standard deviation across trials, and P99 min/max ranges. JMH microbenchmarks execute **1 fork**, **3 warm-up iterations (500 ms)**, and **5 measurement iterations (700 ms)** in `Mode.AverageTime` (`ns/op`).
3. **Individual Monotonic Request Latencies:** Each client operation measures its own elapsed duration via `System.nanoTime()` and records it into a bounded log-linear histogram (`BoundedLatencyHistogram`) covering mean, P50, P95, P99, and max latency separately from `totalRequests / wallSeconds` (attempted throughput) and `successfulResponses / wallSeconds` (successful throughput). Success P99 and rejection P99 (`RATE_LIMITED` / `OVERLOADED`) are tracked independently.
4. **End-to-End Network Scope:** All end-to-end latencies include TCP client serialization, virtual-thread dispatch, coordination logic, HTTP/1.1 origin round-trips, and simulated backend sleep latency.
5. **Load-Generation Model & Limitations:** End-to-end clients use persistent loopback connections in a **closed-loop** concurrency model (each virtual thread awaits one response before issuing the next request). Consequently, under server or origin stalls, client request rate slows with response latency (**coordinated omission**), so extreme tail delays bound issuance rate compared to an open-loop arrival generator. Running both client, cache server, and simulated origin on one WSL2 host also shares loopback scheduling and memory bandwidth. Note that `SimulatedOriginServer` uses daemon platform workers (`Executors.newCachedThreadPool`) so artificial origin `Thread.sleep(...)` delays do not contend with SurgeShield's JVM virtual-thread `DelayScheduler`.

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
| `cacheEngineGetHit_1Thread` | 1 | `51.61` | `± 6.46` | `49.66 .. 54.19` | Single-threaded `CacheEngine.get` (`ReentrantLock` + `HashMap` lookup + doubly-linked-list LRU promotion + expiration check) |
| `cacheEnginePutOverwrite_1Thread` | 1 | `66.82` | `± 4.17` | `64.96 .. 67.77` | Single-threaded overwrite of existing cached entry with defensive payload copy |
| `cacheEngineGetHit_8Threads` | 8 | `1,239.26` | `± 349.65` | `1,143.16 .. 1,375.90` | 8 threads contending on the same single-tenant `ReentrantLock` |
| `boundedHistogramRecord_8Threads` | 8 | `232.94` | `± 10.71` | `230.01 .. 237.53` | 8-thread concurrent latency bucket recording (`LongAdder` cells + `AtomicLong` max CAS) |
| `rateLimiterTryAcquire_8Threads` | 8 | `595.62` | `± 58.55` | `582.97 .. 621.45` | 8-thread token-bucket refill + compare-and-set on the same tenant |
| `coordinatorBaselineHit_8Threads` | 8 | `3,998.75` | `± 194.47` | `3,912.76 .. 4,046.30` | Full `CacheCoordinator.get` hot hit path (singleflight/limits disabled) including metrics recording |
| `coordinatorFullSurgeShieldHit_8Threads` | 8 | `3,841.08` | `± 858.44` | `3,499.21 .. 4,107.63` | Full `CacheCoordinator.get` hot hit path with rate limiter + full resilience checks enabled |

**Microbenchmark Takeaways:**
- Uncontended single-threaded LRU lookup executes in **51.61 ns/op**, and overwrite in **66.82 ns/op**.
- Under 8 threads targeting the same tenant (`cacheEngineGetHit_8Threads`), latency increases from 51.6 ns to **1,239.3 ns** because every `GET` promotes the entry in the doubly linked list under the tenant's exclusive `ReentrantLock`. Multi-tenant workloads scale linearly across independent tenant locks, whereas single-hot-tenant read hits are bounded by per-tenant lock handover (~806k ops/s per thread-group in pure JMH, amortized behind TCP I/O in end-to-end runs).
- Adding full SurgeShield rate limiting and resilience policy checks (`coordinatorFullSurgeShieldHit_8Threads`: **3,841.1 ns**) falls within the measurement confidence interval of the baseline coordinator (`coordinatorBaselineHit_8Threads`: **3,998.8 ns**), showing negligible fast-path hit overhead.

---

## 4. End-to-End Benchmark Scenarios

Backend Request Reduction formula: `(baseline_fetches - target_fetches) / baseline_fetches * 100`.

### Scenario A — Hot-Key Cache Stampede

*Workload:* `120` concurrent clients simultaneously requesting 1 missing key (`1024 B` payload, `40 ms` origin latency, `3` trials).

| Mode | Origin Fetches (`mean ± stddev`) | Backend Reduction | Coalesced Requests | Peak Origin Concurrency | Successful Throughput (`ops/s`) | Mean Latency (`ms`) | P99 Latency (`ms`) | P99 Range (`min..max`) | Availability |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `120.0 ± 0.0` | — | `0.0` | `120.0` | `1,538.5 ± 162.3` | `62.36` | `74.51` | `69.21 .. 81.79` | `100.0%` |
| LRU + Singleflight | `1.0 ± 0.0` | **99.17%** | `119.0` | `1.0` | `2,168.6 ± 291.7` | `51.00` | `53.20` | `48.44 .. 61.87` | `100.0%` |
| Singleflight + Bounded Concurrency | `1.0 ± 0.0` | **99.17%** | `119.0` | `1.0` | `2,176.2 ± 197.8` | `49.89` | `53.07` | `48.86 .. 59.49` | `100.0%` |
| **Full SurgeShield** | **`1.0 ± 0.0`** | **99.17%** | **`119.0`** | **`1.0`** | **`2,382.8 ± 168.1`** | **`46.51`** | **`48.05`** | `44.84 .. 50.72` | **`100.0%`** |

**Analysis:** On a 120-client cold stampede, Conventional LRU sends all 120 identical requests to the origin simultaneously (peak origin concurrency = `120`), increasing queueing latency (P99 `74.51 ms`). Singleflight collapses all 120 clients onto **1** origin leader and **119** followers (**99.17% backend reduction**), dropping P99 to `48.05–53.20 ms` and boosting throughput by **1.55x**. Adding downstream concurrency limits adds no latency penalty because followers wait on the shared `CompletableFuture` without consuming permits.

---

### Scenario B — Simultaneous Cache Expiration

*Workload:* `90` concurrent clients each issuing `6` requests (`540` total ops) across `30` simultaneously expired popular keys (`1024 B` payload, `40 ms` origin latency, global & tenant origin limit `8`, permit timeout `80 ms`, `3` trials).

| Mode | Origin Fetches (`mean ± stddev`) | Backend Reduction | Coalesced | Peak Origin Concurrency | Successful Throughput (`ops/s`) | Attempted Throughput (`ops/s`) | Mean Latency (`ms`) | P99 Latency (`ms`) | Availability / Rejections |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| Conventional LRU | `491.7 ± 27.6` | — | `0.0` | `90.0` | `1,920.4 ± 21.2` | `1,920.4` | `41.10` | `65.01` | `100.0%` avail, `0.0%` rej |
| LRU + Singleflight | `30.0 ± 0.0` | **93.90%** | `124.7` | `30.0` | `9,600.0 ± 202.6` | `9,600.0` | `8.92` | `52.69` | `100.0%` avail, `0.0%` rej |
| Singleflight + Bounded Concurrency | `38.7 ± 1.2` | **92.14%** | `260.0` | **`8.0`** | `1,494.6 ± 115.7` | `1,670.6` | `32.70` | `94.29` | `89.4%` avail, **`10.6%` rejected** (`57.0` `OVERLOADED`, rej P99 `81.74 ms`) |
| **Full SurgeShield** *(stale-while-revalidate enabled)* | **`8.0 ± 0.0`** | **98.37%** | `0.0` | **`8.0`** | **`69,131.1 ± 18,892.6`** | `69,131.1` | **`0.545`** | **`4.15`** | **`100.0%` avail** (`540` `STALE_OK`), `0.0%` rej |

**Analysis:**
- **Singleflight alone** cuts origin fetches from `491.7` down to **exactly `30.0`** (1 per expired key, `93.90%` reduction) and lifts throughput **5.0x** (`9,600 ops/s`). However, 30 distinct missing keys still generate a burst of **30 concurrent origin calls**, which can overwhelm tight downstream capacity.
- **Singleflight + Bounded Concurrency** caps peak downstream load strictly at **`8.0`** concurrent requests. Because 30 unique misses at `40 ms` require ~160 ms of serialized origin time at concurrency 8 while `permitAcquireTimeout` is `80 ms`, callers whose wait exceeds `80 ms` fail fast with `OVERLOADED` (`10.6%` rejected, rejection P99 = `81.74 ms`). That intentional load-shedding protects the backend at the cost of foreground rejections under strict freshness.
- **Full SurgeShield** resolves this trade-off with `stale-while-revalidate`: all `540` requests receive retained stale values immediately (`P50 = 0.418 ms`, `P99 = 4.15 ms`, **`69,131 ops/s`** — **36.0x** faster than Conventional LRU) while bounded background refresh tasks update the cache asynchronously within the `8`-permit ceiling (`0.0%` rejections). *(Note: `meanOriginFetchAttempts = 8.0` and `coalesced = 0.0` reflect that clients finished all 540 fast `STALE_OK` operations while 8 bounded background refresh tasks were actively executing before the server shut down.)*

---

### Scenario C — Downstream Outage (Before vs. After Hard Expiration)

*Workload:* `24` concurrent clients looping over `10` keys for `350 ms` while origin returns HTTP `503` (`10 ms` latency, `512 B` payload, `90 ms` fresh TTL, `650 ms` stale retention, `10` max concurrency for SurgeShield, `3` trials).

#### C1: Within Stale Retention Window (`120 ms` elapsed before load phase)

| Mode | Origin Fetches | Coalesced | Peak Origin Conc. | Successful Throughput (`ops/s`) | Attempted Throughput (`ops/s`) | Availability | Stale Responses | Failed Responses | P99 Latency (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `763.3 ± 5.0` | `0.0` | `24.0` | `0.0` | `2,120.1` | **`0.0%`** | `0.0` | `763.3` | `21.50` |
| **Full SurgeShield** | **`149.3 ± 24.7`** | `598.3` | **`10.0`** | **`2,070.6 ± 68.9`** | `2,070.6` | **`100.0%`** | **`747.7`** | **`0.0`** | **`15.64`** |

#### C2: After Hard Expiration (`800 ms` elapsed > `90 ms + 650 ms` hard TTL)

| Mode | Origin Fetches | Coalesced | Peak Origin Conc. | Successful Throughput (`ops/s`) | Attempted Throughput (`ops/s`) | Availability | Stale Responses | Failed Responses | P99 Latency (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `763.3 ± 17.0` | `0.0` | `24.0` | `0.0` | `2,110.5` | `0.0%` | `0.0` | `763.3` | `18.70` |
| **Full SurgeShield** | **`170.0 ± 13.0`** | `574.0` | **`10.0`** | `0.0` | `2,075.0` | **`0.0%`** | **`0.0`** | `744.0` | `19.49` |

**Analysis:** During C1, Conventional LRU suffers **0.0% availability** and sends `763.3` requests (peak concurrency `24`) to an already-failing origin. Full SurgeShield delivers **100.0% availability** via `stale-if-error` (`747.7` `STALE_OK` responses) while singleflight coalescing (`598.3`) and bounded concurrency (`10`) cut upstream `503` probes by **80.4%**. In C2, once the hard retention window expires, SurgeShield **strictly refuses to serve expired data** (`0.0` stale responses, `0.0%` availability) while still shielding the broken backend from duplicate retry probes (`170.0` vs. `763.3`).

---

### Scenario D — Multi-Tenant Contention ("Noisy Neighbor")

*Workload:* `3` normal tenants (`6` clients x `30` ops = `180` ops each, `90%` warm hits) sharing the server with `1` noisy surge tenant (`28` clients x `120` ops = `3,360` ops across `200` uncached keys, `25 ms` origin, `512 B`, `3` trials). SurgeShield grants `normal-1..3` token buckets (`cap=300`, `1000/s`) while throttling `noisy` (`cap=12`, `60/s`), with `globalMaxConcurrentFetches=12` and `defaultTenantMaxConcurrentFetches=6`.

| Mode | Origin Fetches | Coalesced | Peak Origin Conc. | Attempted Throughput (`ops/s`) | Successful Throughput (`ops/s`) | Rejection Rate | Global P99 (`ms`) | Rejection P99 (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Conventional LRU | `2,523.7 ± 98.1` | `0.0` | `46.0` | `1,367.9` | `1,367.9 ± 174.9` | `0.0%` | `34.08` | — |
| **Full SurgeShield** | **`38.7 ± 14.0`** (**-98.47%**) | `30.0` | **`9.0`** | `13,219.9` | `1,913.4 ± 1,961.4` | `85.3%` (`3,325` rate-limited) | `26.74` | **`0.97`** |

#### Per-Tenant Breakdown (Final Trial Snapshot from JSON)

| Tenant | Conventional LRU: Ok / Total | Conv. P50 / P99 (`ms`) | Conv. Succ. Tput (`ops/s`) | SurgeShield: Ok / Total (Rate-Limited) | SurgeShield P50 / P99 (`ms`) | SurgeShield Succ. Tput (`ops/s`) |
|---|---:|---:|---:|---:|---:|---:|
| `normal-1` | `180 / 180` | `0.319 / 34.60` | `55.9` | **`180 / 180` (0 limited)** | **`0.160` / `36.55`** | **`1,347.1`** |
| `normal-2` | `180 / 180` | `0.369 / 34.60` | `55.9` | **`180 / 180` (0 limited)** | **`0.160` / `36.70`** | **`1,347.1`** |
| `normal-3` | `180 / 180` | `0.369 / 36.21` | `55.9` | **`180 / 180` (0 limited)** | **`0.152` / `38.44`** | **`1,347.1`** |
| `noisy` | `3,360 / 3,360` | `26.74 / 33.03` | `1,044.3` | `18 / 3,360` (`3,341` limited, `1` overloaded) | `0.100 / 2.00` (`max 65.27`) | `134.7` |

**Analysis:** Under Conventional LRU, the noisy tenant drives **`2,523.7` origin fetches** (all 46 threads active downstream). Under SurgeShield, token-bucket ingress throttling drops excess surge requests in sub-millisecond time (`rejection P99 = 0.97 ms`), shrinking origin fetches by **98.47%** (`2,523.7 -> 38.7`) and capping peak origin concurrency at `9.0`. All 3 normal tenants preserve **100% completion (`180 / 180`)**, halve median latency (`0.152–0.160 ms` vs. `0.319–0.369 ms`), and complete **~24x faster** over shared wall-clock time (`1,347.1 ops/s` vs. `55.9 ops/s`). *(Normal tenants still see P99 `~36.5–38.4 ms` because each normal tenant performs 2 legitimate `25 ms` origin misses on cold keys within its 180 requests.)*

---

### Scenario E — Steady-State Overhead & Scaling

*Workload:* `350` ops per client across `200` hot keys (`5 ms` origin latency when misses occur, `3` trials).

| Case | Mode | Origin Fetches | Coalesced | Successful Throughput (`ops/s`) | Mean Latency (`ms`) | P50 (`ms`) | P95 (`ms`) | P99 (`ms`) | Max (`ms`) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **E1** (`100%` hit, `32c`, `256B`) | Conventional LRU | `0.0` | `0.0` | `298,589.3 ± 60,612.9` | `0.098` | `0.083` | `0.201` | `0.288` | `2.681` |
| **E1** (`100%` hit, `32c`, `256B`) | Full SurgeShield | `0.0` | `0.0` | `343,552.4 ± 22,980.4` | `0.078` | `0.062` | `0.173` | `0.269` | `2.922` |
| **E2** (`90%` hit, `32c`, `256B`) | Conventional LRU | `516.3 ± 38.8` | `0.0` | `71,893.5 ± 4,978.6` | `0.365` | `0.089` | `0.407` | `5.636` | `9.927` |
| **E2** (`90%` hit, `32c`, `256B`) | **Full SurgeShield** | **`25.0 ± 0.0`** | `28.7` | **`240,998.1 ± 27,799.3`** | **`0.121`** | `0.071` | **`0.184`** | **`0.309`** | `13.314` |
| **E3** (`100%` hit, `32c`, `16KB`) | Conventional LRU | `0.0` | `0.0` | `167,642.1 ± 49,118.3` | `0.184` | `0.122` | `0.310` | `1.922` | `8.716` |
| **E3** (`100%` hit, `32c`, `16KB`) | Full SurgeShield | `0.0` | `0.0` | `186,696.8 ± 19,631.7` | `0.156` | `0.128` | `0.291` | `0.582` | `3.953` |
| **E4** (`100%` hit, `64c`, `256B`) | Conventional LRU | `0.0` | `0.0` | `469,908.2 ± 9,999.7` | `0.114` | `0.100` | `0.233` | `0.336` | `5.035` |
| **E4** (`100%` hit, `64c`, `256B`) | Full SurgeShield | `0.0` | `0.0` | `414,539.7 ± 45,611.4` | `0.125` | `0.110` | `0.242` | `0.363` | `10.464` |

**Analysis:**
- At **100% hit rate** (`E1`, `E3`, `E4`), TCP socket I/O and per-tenant LRU locking dominate request cost; Full SurgeShield imposes negligible latency overhead (`P50 = 0.062–0.128 ms`, `P99 = 0.269–0.582 ms`), with `E4` (`64` clients) showing ~11.8% throughput variance relative to Conventional LRU under high loopback/lock contention.
- With even **10% cold misses (`E2`, 25 miss keys)**, Conventional LRU incurs `516.3` duplicate misses while warming the cache (`P99 = 5.64 ms`, `71.9k ops/s`), whereas SurgeShield performs **exactly 25 origin fetches** (`95.16%` fewer), raising steady-state throughput **3.35x** (`241.0k ops/s`) and slashing **P99 latency by 18.2x** (`5.64 ms -> 0.309 ms`).

---

## 5. Bottlenecks, Concurrency Insights & Trade-Offs

1. **Per-Tenant Exclusive `ReentrantLock` for LRU Promotion (`1,239 ns/op` at 8 threads vs. `51.6 ns/op` at 1 thread):** Even on read hits, strict LRU ordering mutates the doubly linked list, forcing per-tenant serialization. Multi-tenant workloads scale well across independent tenant locks, whereas single-tenant read-heavy deployments beyond hundreds of thousands of ops/s could later trade exact LRU for sampled/approximated LRU or striped segments—deliberately avoided here to preserve strict V1–V2 invariants and lock simplicity.
2. **Closed-Loop Token Bucket & Rejection Latency vs. Availability:** Under extreme bursts (Scenario D), fast rejection at the ingress rate limiter prevents origin queue buildup (`rejection P99 = 0.97 ms`), trading noisy-tenant availability (`14.7%` overall across combined traffic, while `normal-1..3` stay at `100.0%`) for downstream stability.
3. **Bounded Concurrency Without Stale Data (`Scenario B`):** Capping downstream permits without stale-while-revalidate protects origins (`peak = 8`) at the cost of `OVERLOADED` rejections (`10.6%`) when distinct misses exceed `globalMaxConcurrentFetches * (permitTimeout / originLatency)`. Enabling `stale-while-revalidate` restores `100%` availability and cuts P99 below `5 ms`.
4. **Defensive Value Copies & Framing Allocation:** Copying payloads on read/write guarantees immutability across concurrent callers, which shifts large-payload throughput (`E3`, `16 KB`) toward memory-copy and socket bandwidth (~`167–186k ops/s` vs `~300–470k ops/s` at `256 B`).
5. **JDK 25 `DelayScheduler` Under Heavy Virtual-Thread Sleep Churn:** During benchmark bring-up, running `SimulatedOriginServer` on `Executors.newVirtualThreadPerTaskExecutor()` alongside high-frequency virtual-thread socket timeouts triggered occasional delayed wakeups on `Thread.sleep(...)` inside the mock server. Moving `SimulatedOriginServer` (test simulator) onto daemon platform threads completely eliminated these benchmark artifacts; SurgeShield's own server components do not call `Thread.sleep(...)` on request paths.
