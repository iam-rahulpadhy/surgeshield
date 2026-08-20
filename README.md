# SurgeShield

A traffic-resilient caching server built in Java to reduce backend load during traffic spikes, cache expiration and temporary service outages.

When a popular cache entry expires, hundreds of requests may try to fetch the same data at once. SurgeShield tackles this **cache stampede** by sharing a single backend fetch across overlapping requests. It also limits downstream concurrency and serves stale data when a temporary failure makes fresh data unavailable.

The interactive demo compares SurgeShield with a conventional LRU cache using real TCP and HTTP requests against a simulated backend.

## Features

- **Concurrent caching:** tenant-isolated LRU caches with active and lazy expiration.
- **Singleflight:** per-key `CompletableFuture` coordination to avoid duplicate backend fetches.
- **Overload protection:** global and per-tenant semaphore limits, plus token-bucket rate limiting.
- **Failure handling:** background refresh and stale-if-error fallback within a configured retention window.
- **TCP server:** persistent connections handled using Java virtual threads.
- **Interactive simulator:** side-by-side measurements of backend calls, latency and throughput.

## Architecture

```mermaid
flowchart TD
    UI[Browser demo] -->|HTTP| E[Experiment runner]
    CLI[Benchmark CLI] --> E
    E --> C[Concurrent TCP clients]
    C --> S[TCP server / Virtual threads]
    S --> R[Cache coordinator]
    R --> T[Per-tenant token bucket]
    R --> L[Per-tenant LRU cache / TTL]
    R --> F[Singleflight / CompletableFuture]
    F --> P[Global and tenant semaphores]
    P --> H[HTTP origin loader]
    H --> O[Simulated backend]
```

Fresh cache hits return immediately. On a miss, overlapping requests for the same tenant and key share a future. The leader fetches from the origin outside the cache lock, while followers await its result. Stale entries may be refreshed in the background or returned after an eligible failure, but hard-expired data is never served.

## Benchmark results

Hot-key stampede test: **48 concurrent clients**, one request per client, 40 ms simulated origin delay, five recorded trials after warm-up. Both implementations use the same local TCP/HTTP transport and workload.

| Metric | Conventional LRU | SurgeShield |
| --- | ---: | ---: |
| Backend HTTP requests | 48 | 1 |
| Successful burst throughput | 638 ops/s | 998 ops/s |
| P99 latency | 73.8 ms | 47.9 ms |
| Successful responses | 48/48 | 48/48 |

SurgeShield reduced backend requests by **97.9%** in every recorded stampede trial. Median P99 latency was **35.2% lower**. In the separate outage scenario, all 48 requests received eligible stale data, compared with zero successful baseline responses in each trial.

Timing figures are medians across the five local trials. These are synthetic, short-burst measurements, not sustained production throughput. P99 with 48 samples is effectively the maximum observed latency. Under overload, SurgeShield may reject excess requests rather than overwhelm the origin.

## Tech stack

Java 25 · Maven · TCP sockets · Virtual threads · `ReentrantLock` · `CompletableFuture` · `Semaphore` · JUnit 5 · HTML/CSS/JavaScript · Docker · GitHub Actions

## Run locally

**Using Docker**

```bash
docker compose up --build -d
```

Open [localhost:8080](http://localhost:8080). If that port is occupied, use `DEMO_PORT=8081 docker compose up --build -d` and open [localhost:8081](http://localhost:8081). Stop with `docker compose down`.

**Without Docker** (JDK 25 and Maven)

```bash
mvn clean package
java -cp target/surgeshield-0.1.0-SNAPSHOT.jar com.rahulreigns.surgeshield.Main
```

## Tests and benchmarks

```bash
mvn clean test
bash benchmarks/run-benchmarks.sh 48 5
```

The benchmark script writes `benchmarks/local-results.csv` and `benchmarks/local-environment.txt`. The live demo runs its own bounded experiments instead of displaying fixed results. Additional archived experiments and methodology are available in the [benchmark report](benchmarks/BENCHMARK_REPORT.md).

## Scope

SurgeShield is a single-node, read-through caching server, not a Redis replacement. It has no persistence, distributed coordination or public TCP authentication/TLS. The demo uses synthetic data and binds to loopback by default. Public deployment requires appropriate access controls and additional security testing.
