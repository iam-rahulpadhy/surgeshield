# SurgeShield — Traffic-Resilient Caching Engine

**SurgeShield** is a single-node, multi-tenant, concurrent, TCP-based caching server engineered in **Java 25** to protect downstream services from cache stampedes, sudden traffic spikes, simultaneous cache expirations, temporary backend outages, and noisy-neighbor tenant surges.

> **Why SurgeShield is different from a conventional caching engine:**  
> Rather than replicating general-purpose distributed stores like Redis or acting as a passive key-value lookup table, SurgeShield sits inline as a **resilience layer** combining strict tenant isolation with singleflight request coalescing, bounded downstream semaphores, stale-while-revalidate background refresh, stale-if-error outage survival, and per-tenant token-bucket admission control.

---

## 1. Project Overview

SurgeShield provides:

- **Thread-safe, multi-tenant LRU cache storage** with per-tenant `ReentrantLock` isolation, monotonic TTL deadlines, lazy expiration, and bounded active sweeping.
- **Persistent virtual-thread TCP server** (`ServerSocket` + custom length-prefixed binary protocol) decoupled from cache coordination and upstream loading.
- **Read-through resilience pipeline**: token-bucket rate limiting → freshness/stale check → asynchronous background refresh → `CompletableFuture` singleflight coalescing → tenant-first/global-second `Semaphore` concurrency limits → HTTP/1.1 `OriginLoader`.
- **Operational telemetry & reproducible benchmarking**: lock-free `LongAdder` counters, fixed-memory `BoundedLatencyHistogram` quantization, JMH microbenchmarks, and an end-to-end TCP load harness.
- **Interactive simulation dashboard & Docker deployment**: React + Chart.js web UI communicating exclusively with a bounded Java HTTP Demo API (`com.sun.net.httpserver.HttpServer`) that isolates loopback TCP cache simulations from external browser traffic.

---

## 2. Real-World Problem Statement

Consider a university results portal, ticketing checkout, or flash-sale API serving thousands of concurrent users from a shared cache:

1. **Cold misses or simultaneous TTL expiration** leave many concurrent threads querying the same hot key at once.
2. Under a **slow or temporarily failing origin**, downstream thread pools fill up waiting for duplicate database/HTTP queries, cascading timeouts upstream to every tenant—even healthy tenants whose cached keys are unaffected.
3. Without **per-tenant admission quotas** or **graceful stale fallbacks**, one noisy client surge can exhaust shared origin capacity and drop overall system availability to `0%`.

---

## 3. Explanation of Cache Stampedes

When a popular key expires (or is cold at startup) while $N$ concurrent requests arrive before any response finishes populating the cache:

```text
Conventional LRU:
  Client 1..120 ──▶ Cache Miss ──▶ 120 simultaneous HTTP/DB calls to Origin (120x redundant load)

SurgeShield (Singleflight):
  Client 1      ──▶ Cache Miss (Leader)   ──▶ 1 bounded Origin call ──▶ Populate Cache & Complete Future
  Clients 2..120 ──▶ Joins same Future (Followers, 0 extra origin calls, 0 origin permits consumed)
```

In a conventional cache, concurrency amplifies backend load linearly with client count. SurgeShield collapses overlapping in-flight misses for the same `(tenantId, key)` into **one leader fetch** and **N-1 followers**, and caps total cross-key concurrency even when hundreds of *distinct* keys expire together.

---

## 4. SurgeShield's Solution

SurgeShield layers five orthogonal mechanisms inside `CacheCoordinator`:

1. **Per-Tenant Token-Bucket Rate Limiting (`TokenBucketRateLimiter`)**: Sheds abusive burst traffic in sub-millisecond time at ingress (`RATE_LIMITED`) before downstream resources are touched.
2. **Dual-Deadline Freshness & Stale Retention (`CacheEngine` / `TenantCache`)**: Separates *fresh TTL* from *hard-expiration retention* so stale entries can still protect availability during refreshes or outages without ever leaking hard-expired data.
3. **Request-Triggered Asynchronous Refresh (`BackgroundRefreshManager`)**: Under `stale-while-revalidate`, callers receive retained stale payloads immediately while a bounded background worker refreshes the entry with per-key failure backoff/cooldown.
4. **Per-Key Singleflight Coalescing (`CompletableFuture` + `ConcurrentHashMap<CacheKey, ...>`)**: Ensures at most one active origin fetch per `(tenantId, key)` inside the node, rechecking the cache inside the leader and ensuring blocking I/O never occurs inside map atomic callbacks or cache locks.
5. **Bounded Downstream Concurrency (`DownstreamConcurrencyLimiter`) & Stale-If-Error**: Enforces fair tenant-then-global `Semaphore` limits with bounded wait timeouts (`OVERLOADED` fast-fail) and serves eligible stale entries (`STALE_OK`) on transient `5xx`/network outages.

---

## 5. Architecture Diagram

```mermaid
flowchart TD
    Clients["Concurrent TCP Clients"] --> Tcp["TcpServer (Virtual Threads, Bounded Active Connections)"]
    Tcp --> Codec["ProtocolCodec & CommandDispatcher (Length-Prefixed Binary Frames)"]
    Codec --> Rate["TokenBucketRateLimiter (Per-Tenant Monotonic Buckets)"]
    Rate --> Coord["CacheCoordinator"]

    Coord --> Cache["CacheEngine / TenantCache (HashMap + Doubly Linked List, Per-Tenant ReentrantLock)"]
    Coord --> Expiry["ExpirationSweeper (Bounded Active Sweep + Lazy Expiry)"]
    Coord --> Refresh["BackgroundRefreshManager (Bounded Executor + Exponential Backoff)"]
    Coord --> SF["Singleflight Registry (ConcurrentHashMap<CacheKey, CompletableFuture>)"]
    Coord --> Limiter["DownstreamConcurrencyLimiter (Tenant Semaphore -> Global Semaphore)"]

    Limiter --> Origin["HttpOriginLoader (Java HttpClient, HTTP/1.1, Connect & Request Timeouts)"]
    Origin --> Backend["Downstream Service / SimulatedOriginServer"]

    Metrics["MetricsRegistry (LongAdder + BoundedLatencyHistogram)"] -.-> Coord
    Metrics -.-> Cache

    Browser["React + Chart.js Dashboard"] -->|HTTP/JSON Only| DemoAPI["DemoApiServer (Bounded Sessions, Params & Timeouts)"]
    DemoAPI -->|Internal Loopback Simulations| Tcp
```

---

## 6. Core Features

| Area | Implemented Capabilities |
|---|---|
| **Storage Engine** | Per-tenant namespaces, strict O(1) average `HashMap` + custom doubly linked list LRU, defensive `byte[]` payload copy boundaries, tenant/entry/byte resource limits |
| **Expiration** | Dual deadlines (fresh TTL + stale retention), monotonic `TimeSource`, lazy expiration on read, bounded non-blocking `ExpirationSweeper` |
| **TCP Networking** | Persistent virtual-thread connections, `SO_TIMEOUT`, bounded `maxActiveConnections`, frame validation prior to buffer allocation, graceful drain/shutdown |
| **Resilience** | Per-key singleflight coalescing, fair tenant→global origin semaphores, stale-while-revalidate background refresh with cooldown backoff, stale-if-error transient failure fallback, per-tenant token-bucket rate limits |
| **Observability** | Mutually exclusive terminal outcome counters, hit/miss/eviction/expiration/leader/follower/coalesced stats, active/peak origin gauges, bounded log-linear latency histogram |
| **Verification & Demo** | 69 JUnit 5 tests, JMH microbenchmarks, end-to-end TCP benchmark runner (Scenarios A–E), bounded HTTP Demo API, React + Chart.js live simulator, Docker & CI |

---

## 7. Technology Stack

| Component | Technology |
|---|---|
| Language & Runtime | Java 25 (LTS, OpenJDK 25.0.2 verified) |
| Build & Testing | Apache Maven (`3.9.x`), JUnit 5 (`5.12.2`), JMH (`1.37`) |
| Concurrency | `ReentrantLock`, `ConcurrentHashMap`, `CompletableFuture`, `Semaphore`, Virtual Threads, `ScheduledExecutorService`, `LongAdder`, `AtomicLong` |
| Networking & HTTP | `ServerSocket` / `Socket`, `java.net.http.HttpClient`, `com.sun.net.httpserver.HttpServer` (no Spring Boot / Netty / external JSON runtime deps) |
| Frontend Dashboard | React 18, Vite 5, Chart.js 4, Vanilla CSS |
| Deployment & CI | Multi-stage Dockerfile, Docker Compose, GitHub Actions |

---

## 8. Getting-Started Instructions

### Prerequisites
- **JDK 25** and **Maven 3.9+**
- **Node.js 18+/20+** and **npm** *(for local frontend build/dev server)*
- **Docker / Docker Compose** *(optional, for containerized demo startup)*

### 1. Build and Run All Automated Tests

```bash
mvn clean test
java -cp target/classes com.rahulreigns.surgeshield.Main
```

### 2. Run Reproducible Benchmarks (End-to-End TCP + JMH)

```bash
./benchmarks/run-benchmarks.sh benchmarks/results
```

Writes [`benchmark-results.csv`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.csv), [`benchmark-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.json), and [`jmh-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/jmh-results.json).

### 3. Run the Interactive Demo Locally

**Option A — Unified Java HTTP server (serves both Demo API and built React dashboard on port 8080):**

```bash
# Build frontend static bundle and backend JAR
cd frontend && npm install && npm run build && cd ..
mvn -DskipTests package

# Start Demo API + Dashboard (raw TCP servers stay strictly internal on 127.0.0.1)
java -cp target/surgeshield-0.1.0-SNAPSHOT.jar com.rahulreigns.surgeshield.demo.DemoMain
```

Open `http://127.0.0.1:8080`.

**Option B — Development mode (live reload Vite frontend + Demo API backend):**

```bash
# Terminal 1: Demo API on 127.0.0.1:8080
mvn -q compile exec:java -Dexec.mainClass="com.rahulreigns.surgeshield.demo.DemoMain"

# Terminal 2: React dev server on 127.0.0.1:5173 (proxies /api -> :8080)
cd frontend && npm run dev
```

### 4. Run via Docker Compose

```bash
docker compose up --build
```

Open `http://localhost:8080`. Healthcheck polls `/api/health` every `15s`. Stop cleanly with `docker compose down` (`SIGTERM` triggers `DemoMain`'s shutdown hook).

---

## 9. Configuration Options

### Core Cache Storage (`CacheConfig.Builder`)

| Option | Default | Description |
|---|---|---|
| `maxTenants` | `1,024` | Maximum concurrent registered tenants |
| `maxEntriesPerTenant` | `100,000` | Maximum cache entries allowed per tenant |
| `maxTotalEntries` | `1,000,000` | Aggregate entry ceiling across all tenants |
| `maxKeyBytes` | `4,096` | Maximum UTF-8 byte length for cache keys |
| `maxValueBytes` | `1,048,576` | Maximum `byte[]` value payload size (`1 MiB`) |
| `minFreshTtl` / `maxFreshTtl` | `1 ns` / `365 days` | Allowed range for entry freshness TTLs |
| `maxStaleRetention` | `365 days` | Allowed ceiling for stale retention windows |
| `defaultFreshTtl` | `10 seconds` | Default freshness lifetime on write |
| `defaultStaleRetention` | `0` (`Duration.ZERO`) | Default post-freshness retention window |
| `sweepInterval` | `1 second` | Active background expiration cadence (`0` disables scheduler) |
| `sweepBatchSize` | `32` | Max entries inspected per tenant sweep tick |

### Resilience & Coordination (`CoordinatorConfig.Builder`)

| Option | Default | Description |
|---|---|---|
| `globalMaxConcurrentFetches` | `64` | Global `Semaphore` permits across all origins |
| `defaultTenantMaxConcurrentFetches` | `16` | Default per-tenant `Semaphore` permits |
| `permitAcquireTimeout` | `250 ms` | Max wait before returning `OVERLOADED` |
| `followerWaitTimeout` | `5 seconds` | Max follower wait on shared singleflight `CompletableFuture` |
| `originFetchTimeout` | `5 seconds` | Bounded timeout on each origin load task |
| `maxInFlightOperations` | `4,096` | Bound on simultaneous active singleflight keys |
| `maxConcurrentOriginWaiters` | `1,024` | Bound on virtual threads queued waiting for permits |
| `defaultResiliencePolicy` | `strict()` (`false`, `false`) | `staleIfErrorEnabled` & `staleWhileRevalidateEnabled` |
| `defaultRateLimitPolicy` | `unlimited()` | Default token-bucket rate limit (`RateLimitPolicy.of(cap, rate)`) |
| `refreshMaxConcurrency` | `16` | Bounded thread count for background refreshes |
| `refreshQueueCapacity` | `256` | Bounded `ArrayBlockingQueue` capacity for background refreshes |
| `refreshFailureCooldown` / `refreshMaxBackoff` | `1 second` / `30 seconds` | Exponential backoff bounds on failing refresh keys |
| `singleflightEnabled` / `downstreamConcurrencyLimitEnabled` | `true` / `true` | Toggles enabling apples-to-apples conventional baseline benchmarking |

### TCP Server (`ServerConfig.Builder`)

| Option | Default | Description |
|---|---|---|
| `host` / `port` | `127.0.0.1` / `9090` | Listening bind address and port (`0` selects ephemeral port) |
| `backlog` | `128` | TCP `ServerSocket` accept backlog |
| `readTimeout` | `10 seconds` | Socket `SO_TIMEOUT` guarding idle client reads |
| `maxActiveConnections` | `1,024` | Simultaneous client socket permit cap (`OVERLOADED` on exhaustion) |
| `maxRequestBytes` / `maxResponseBytes` | `64 KiB` / `2 MiB` | Pre-allocation frame size bounds |
| `shutdownGracePeriod` | `2 seconds` | Drain grace wait on `TcpServer.close()` |

### Demo HTTP API Environment Variables (`DemoConfig`)

| Env Var | Default | Safe Bounds / Notes |
|---|---|---|
| `DEMO_HOST` | `127.0.0.1` | Use `0.0.0.0` inside Docker containers |
| `DEMO_PORT` | `8080` | HTTP port exposing Demo API & React UI |
| `DEMO_MAX_CONCURRENT_RUNS` | `2` | `[1, 16]`; excess concurrent runs get HTTP `429` |
| `DEMO_RUN_TIMEOUT_SECONDS` | `15` | `[1, 60]`; hung runs abort with HTTP `504` |
| `DEMO_STATIC_DIR` | `frontend/dist` | Directory containing built Vite assets |
| `DEMO_PRERECORDED_PATH` | `benchmarks/results/benchmark-results.json` | Optional reference report surfaced at `/api/prerecorded` |

---

## 10. TCP Protocol Documentation

SurgeShield uses a compact, big-endian, length-prefixed binary protocol (`ProtocolCodec.java`) so binary payloads containing spaces or newlines never cause framing corruption. Frame lengths are checked before buffer allocation.

### Request Frame Layout

```text
+-------------------+------------+------------------------+
| frameLength (4B)  | opCode (1B)| operation payload      |
+-------------------+------------+------------------------+
```

| Command | `opCode` | Payload Format | Description |
|---|---|---|---|
| `PING` | `0x01` | *(empty)* | Health check returning `OK` (`"PONG"`) |
| `GET` | `0x02` | `[tenantLen:2B unsigned][tenantUtf8][keyLen:4B][keyUtf8]` | Read-through / resilient lookup |
| `STATUS` | `0x03` | *(empty)* | Returns `OK` (`"STATUS=UP activeConnections=N registeredTenants=M"`) |

### Response Frame Layout & Status Codes

```text
+-------------------+--------------+-------------------+-------------------+
| frameLength (4B)  | status (1B)  | payloadLen (4B)   | payload bytes     |
+-------------------+--------------+-------------------+-------------------+
```

| Status | Byte | Meaning |
|---|---|---|
| `OK` | `0x00` | Fresh hit, origin read-through load, `PING`, or `STATUS` payload |
| `NOT_FOUND` | `0x01` | Confirmed resource absence from origin (`404`/`410`) |
| `INVALID_COMMAND` | `0x02` | Malformed frame, invalid UTF-8, or oversized key/request |
| `UNKNOWN_TENANT` | `0x03` | Request targets an unregistered `tenantId` |
| `UPSTREAM_ERROR` | `0x04` | Upstream timeout, `5xx`, or non-retryable rejection with no stale fallback |
| `INTERNAL_ERROR` | `0x05` | Unexpected coordination error or response frame exceeds `maxResponseBytes` |
| `OVERLOADED` | `0x06` | Active TCP connection cap, in-flight cap, or downstream permit timeout hit |
| `STALE_OK` | `0x07` | Eligible retained stale payload served via `stale-while-revalidate` or `stale-if-error` |
| `RATE_LIMITED` | `0x08` | Per-tenant token-bucket admission limit exceeded |

---

## 11. Usage Examples

### Embedded Server & TCP Client (Java)

```java
CacheConfig cacheConfig = CacheConfig.builder()
        .defaultFreshTtl(Duration.ofSeconds(30))
        .defaultStaleRetention(Duration.ofSeconds(120))
        .build();

CoordinatorConfig coordConfig = CoordinatorConfig.builder()
        .globalMaxConcurrentFetches(64)
        .defaultTenantMaxConcurrentFetches(16)
        .defaultResiliencePolicy(TenantResiliencePolicy.full())
        .tenantRateLimitPolicy("portal", RateLimitPolicy.of(100, 500.0))
        .build();

try (CacheEngine<String, byte[]> cache = new CacheEngine<>(cacheConfig);
     HttpOriginLoader origin = new HttpOriginLoader(
             Map.of("portal", URI.create("http://127.0.0.1:8081/origin")),
             Duration.ofSeconds(2), Duration.ofSeconds(3), 1024 * 1024);
     CacheCoordinator coordinator = new CacheCoordinator(cache, origin, coordConfig);
     TcpServer server = new TcpServer(ServerConfig.defaults(), coordinator)) {

    cache.addTenant("portal", 10_000);
    server.start();

    try (SurgeShieldClient client = new SurgeShieldClient("127.0.0.1", server.port())) {
        ProtocolResponse ping = client.ping();          // OK -> "PONG"
        ProtocolResponse res = client.get("portal", "results-2026"); // OK / STALE_OK / ...
    }
}
```

### Triggering a Live Simulation via the Demo HTTP API

```bash
curl -s -X POST http://127.0.0.1:8080/api/simulate \
  -H "Content-Type: application/json" \
  -d '{
    "scenario": "HOT_KEY_STAMPEDE",
    "concurrentClients": 48,
    "requestVolume": 480,
    "originLatencyMs": 40,
    "cacheTtlMs": 2000
  }'
```

---

## 12. Concurrency Design

- **Per-Tenant Storage Locking:** Every `TenantCache` owns an independent `ReentrantLock` protecting its `HashMap` + doubly linked list as a single invariant structure (`try ... finally { lock.unlock(); }`), with zero shared global lock across unrelated tenants.
- **No Blocking I/O Under Locks or ConcurrentHashMap Callbacks:** `CacheCoordinator` releases cache locks immediately after lookup/insert and registers singleflight `CompletableFuture`s with `putIfAbsent` before running network I/O.
- **Conditional In-Flight Cleanup & Load Tokens:** Leaders remove `(cacheKey, future)` conditionally via `inFlight.remove(cacheKey, future)` so late completions never erase newer operations, and `CacheEngine.putIfLoadTokenValid` uses monotonic per-key `loadToken` versions so stale fetches never resurrect explicitly dropped/updated values.
- **Deadlock-Free Permit Ordering:** `DownstreamConcurrencyLimiter` acquires the per-tenant `Semaphore` first and the global `Semaphore` second within a shared `deadline`, immediately releasing the tenant permit if global acquisition fails or times out.
- **Lock-Free Telemetry:** Counters use `LongAdder`, max latency and peak concurrency use `AtomicLong` / `AtomicInteger` CAS updates, and `BoundedLatencyHistogram` aggregates samples in constant memory.

---

## 13. Cache Freshness Lifecycle

```mermaid
stateDiagram-v2
    [*] --> ABSENT
    ABSENT --> FRESH : put() / Origin Success (freshDeadline = now + freshTtl)
    FRESH --> STALE : now >= freshDeadline
    STALE --> FRESH : Background or Foreground Refresh Success
    STALE --> HARD_EXPIRED : now >= hardDeadline (freshDeadline + staleRetention)
    HARD_EXPIRED --> ABSENT : Lazy Removal on Access OR Bounded Active Sweep
```

- **Normal Lookup (`CacheEngine.get`):** Returns non-null values **only** in `FRESH`; lazy-removes `HARD_EXPIRED` entries and leaves `STALE` entries intact for resilience inspection (`CacheEngine.inspect`).
- **Stale-While-Revalidate vs. Stale-If-Error:** Configured independently per tenant (`TenantResiliencePolicy`). Background refresh runs via bounded `ThreadPoolExecutor` (`ArrayBlockingQueue`) and per-key failure backoff; transient `5xx`/I/O failures trigger `stale-if-error` within `hardDeadline`, while `404`/`410` or `4xx` non-retryable failures drop the stale copy and never mask confirmed deletions.

---

## 14. Benchmark Methodology

All end-to-end and microbenchmark results in [`BENCHMARK_REPORT.md`](file:///home/rahul/projects/surgeshield/benchmarks/BENCHMARK_REPORT.md) were executed with:

- **System:** `Linux 6.6.87.2-microsoft-standard-wsl2` (`amd64`), 16 CPUs, OpenJDK `25.0.2+10-LTS`, max JVM heap `2,053,111,808` bytes (~1.91 GiB). (`2026-12-14T18:54:50Z` benchmark run.)
- **Apples-to-Apples Modes:** `Conventional LRU`, `LRU + Singleflight`, `Singleflight + Bounded Concurrency`, and `Full SurgeShield` all execute through the exact same `SurgeShieldClient` → `TcpServer` → `CacheCoordinator` → `HttpOriginLoader` (`HTTP/1.1`) → `SimulatedOriginServer` pipeline (`CoordinatorConfig` toggles features without changing networking).
- **Warm-Up & Trials:** Each end-to-end scenario runs **1 warm-up trial** + **3 measured trials** using persistent closed-loop virtual threads recording individual `System.nanoTime()` request durations (distinct from `totalOps / wallSeconds` throughput). JMH microbenchmarks (`CacheMicrobenchmark`) run **1 fork**, **3 warm-up iterations (500 ms)**, and **5 measurement iterations (700 ms)** in `Mode.AverageTime`.
- **Coordinated Omission Note:** Closed-loop clients wait for each reply before issuing the next request, which bounds arrival rate during server stalls compared to open-loop load generators.

---

## 15. Actual Benchmark Results

Measured directly from [`benchmarks/results/benchmark-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/benchmark-results.json) and [`benchmarks/results/jmh-results.json`](file:///home/rahul/projects/surgeshield/benchmarks/results/jmh-results.json):

### End-to-End Summary

| Scenario | Conventional LRU | Full SurgeShield | Measured Impact |
|---|---|---|---|
| **A: Hot-Key Stampede** (`120c -> 1 key`, `40ms` origin) | `120.0` fetches, `120` peak conc., `1,591.5 ops/s`, P99 `71.78 ms` | `1.0` fetch, `119.0` coalesced, `1` peak conc., `2,480.1 ops/s`, P99 `47.11 ms` | **99.17% backend request reduction**, `1.56x` throughput, `-34.4%` P99 |
| **B: Simultaneous Expiration** (`90c`, `30` expired keys, `8` limit) | `128.3` fetches, `90` peak conc., `5,074.6 ops/s`, P99 `65.70 ms` | `8.0` fetches, `8` peak conc., `43,257.7 ops/s`, P99 `8.52 ms`, `100%` avail (`540` stale) | **93.77% reduction**, `8.52x` throughput via stale-while-revalidate |
| **C1: Origin 503 Outage (Within Retention)** (`24c`) | `751.3` fetches, **`0.0%` availability**, `0.0 ops/s` | `135.7` fetches (`607.0` coalesced), **`100.0%` avail** (`742.7` stale), `2,069.3 ops/s`, P99 `17.91 ms` | Continuous availability during upstream outage (**81.94%** fewer probes) |
| **C2: Origin 503 Outage (After Hard Expiry)** (`24c`) | `764.0` fetches, `0.0%` availability | `139.3` fetches (`602.0` coalesced), `0.0` stale serves, `0.0%` avail | Strictly rejects hard-expired entries while cutting 503 probes |
| **D: Multi-Tenant Contention** (`3` normal vs `1` noisy) | `3,345.3` fetches, `46` peak conc., normal `54.9 ops/s`, normal P50 `0.48–0.54 ms`, P99 `38.80 ms` | `42.3` fetches (**-98.73%**), `9` peak conc., `3,322` noisy rate-limited (rej P99 `0.759 ms`), normal `750.2 ops/s`, normal P50 `0.16–0.18 ms`, P99 `26.6–27.8 ms` | **100% completion** (`~3x` faster P50, `13.7x` wall completion) for unaffected tenants |
| **E1: Steady State (`100%` hit, `32c`, `256B`)** | `283,582.7 ops/s`, P99 `0.343 ms` | `254,171.3 ops/s`, P99 `0.653 ms` | Low steady-state overhead |
| **E2: Steady State (`90%` hit, `32c`, `256B`)** | `38.3` fetches (`32` peak), `263,970.5 ops/s`, P99 `0.277 ms` | `25.0` fetches (`16` peak), `261,544.6 ops/s`, P99 `0.442 ms` | **34.8% fewer cold fetches**; ~equal steady throughput once warmed |
| **E4: Steady State (`100%` hit, `64c`, `256B`)** | `556,287.7 ops/s`, P99 `0.264 ms` | `528,940.5 ops/s`, P99 `0.287 ms` | **~4.9%** throughput overhead at `528k+ ops/s` |

### JMH Microbenchmarks (`Mode.AverageTime`, in-memory)

| Benchmark | Threads | Mean Score (`ns/op`) |
|---|---:|---:|
| `cacheEngineGetHit_1Thread` | 1 | `51.19 ± 3.28` |
| `cacheEnginePutOverwrite_1Thread` | 1 | `67.73 ± 6.10` |
| `cacheEngineGetHit_8Threads` | 8 | `1,301.14 ± 217.73` |
| `boundedHistogramRecord_8Threads` | 8 | `318.29 ± 12.55` |
| `rateLimiterTryAcquire_8Threads` | 8 | `650.55 ± 22.04` |
| `coordinatorBaselineHit_8Threads` | 8 | `4,164.22 ± 966.72` |
| `coordinatorFullSurgeShieldHit_8Threads` | 8 | `3,966.98 ± 594.40` |

See [`benchmarks/BENCHMARK_REPORT.md`](file:///home/rahul/projects/surgeshield/benchmarks/BENCHMARK_REPORT.md) for Scenario B intermediate breakdowns, Scenario E3 `16KB` scaling, and variance analysis.

---

## 16. Testing Strategy

Automated testing spans **69 JUnit 5 tests** across 14 test classes plus the V1 `Main` invariant verifier:

- **Data structure & thread safety:** `TenantCacheTest` (10), `CacheEngineTest` (6), `Main` (6 smoke invariants) using `CountDownLatch`/`CyclicBarrier` coordination.
- **Expiration & resource limits:** `ExpirationAndLimitsTest` (12) using deterministic `FakeTimeSource` boundaries.
- **Networking & origin loaders:** `ProtocolCodecTest` (3), `TcpServerIntegrationTest` (7), `OriginLoaderTest` (3).
- **Singleflight, resilience & rate limiting:** `CacheCoordinatorTest` (1), `SingleflightCoordinatorTest` (6), `DownstreamConcurrencyLimiterTest` (2), `ResilienceAndRefreshCoordinatorTest` (7), `TokenBucketRateLimiterTest` (4).
- **Telemetry, benchmarks & Demo API safety:** `MetricsTest` (3), `BenchmarkHarnessTest` (1 fast smoke run verifying CSV/JSON & stampede reduction), `DemoApiServerTest` (4 covering HTTP bounds, URL injection rejection, payload limits, 429 session capping, 504 timeouts, traversal guards, and live end-to-end TCP simulations).

GitHub Actions CI ([`.github/workflows/ci.yml`](file:///home/rahul/projects/surgeshield/.github/workflows/ci.yml)) runs `mvn -B clean test`, `mvn -B -DskipTests package`, `Main`, and `frontend` production build checks automatically on pushes/PRs while keeping multi-minute benchmark sweeps manual.

---

## 17. Design Trade-Offs

- **Exact Per-Tenant LRU Lock vs. Lock-Free / Sampled Eviction:** Protecting each tenant's `HashMap` + doubly linked list with one `ReentrantLock` keeps invariants simple and race-free (`51.6 ns/op` uncontended), at the cost of serialization when many threads hit the same hot tenant (`1,239 ns/op` at 8 threads). Multi-tenant workloads scale independently across tenant locks.
- **Fail-Fast Bounded Waiting vs. Unbounded Queues:** Bounded `permitAcquireTimeout`, `ArrayBlockingQueue`, and `RateLimitPolicy` reject overload early (`OVERLOADED` / `RATE_LIMITED`) instead of letting memory or latency grow unboundedly during prolonged spikes.
- **Defensive Byte Array Copies:** Copying cached `byte[]` payloads on insert/read prevents caller mutation bugs at the cost of extra memory copy bandwidth on large (`16 KB+`) payloads.

---

## 18. Known Limitations

- **Single-Node Only:** By design (and per scope constraints), singleflight coalescing, LRU cache state, and token buckets are process-local—there is no distributed replication, sharding, or cross-node consensus.
- **Simulated / In-Memory Demonstration:** The Demo API isolates every simulation on loopback `127.0.0.1` using synthetic payloads and `SimulatedOriginServer` rather than connecting to arbitrary external origins.
- **Docker Execution in Current WSL2 Sandbox:** The `Dockerfile` and `docker-compose.yml` are written against standard Docker Compose + Eclipse Temurin 25 + Node 20 images, but Docker daemon integration was not enabled inside the local WSL2 environment where V8 was authored, so container runtime startup should be verified on a Docker-enabled host.
- **JDK 25 Virtual Thread Timer Interaction in Mock Servers:** Under high-frequency microsecond loopback bursts with `Thread.sleep(...)` delays inside JDK `HttpServer` virtual-thread workers, JDK 25's shared `DelayScheduler` experienced delayed wakeups; `SimulatedOriginServer` mitigates this cleanly by executing simulated origin handlers on daemon platform threads.

---

## 19. Live Demonstration Link & Deployment Status

SurgeShield is **not currently deployed to a public URL**; both the Vite/React production bundle (`frontend/dist`) and the full Java 25 stack run locally or via `docker compose up --build` at `http://127.0.0.1:8080`.
