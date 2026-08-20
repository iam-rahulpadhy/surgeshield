# SurgeShield

**Traffic-resilient caching engine — simplified edition**

A single-node, multi-tenant Java read-through cache demonstrating how request coalescing, bounded backend concurrency and stale-data policies reduce pressure on downstream services. A live browser demo compares it with a conventional LRU cache using real local TCP and HTTP traffic against a synthetic origin.

## Run it

### Docker (recommended for the existing Windows/WSL setup)

```bash
docker compose down
docker compose up --build -d
docker compose ps
```

Open **http://localhost:8080**. If port 8080 is occupied, run `DEMO_PORT=8081 docker compose up --build -d` and open http://localhost:8081. The published demo port is loopback-only by default. Stop with `docker compose down`.

### Without Docker

With JDK 25 and Maven:

```bash
mvn clean package
java -cp target/surgeshield-0.1.0-SNAPSHOT.jar com.rahulreigns.surgeshield.Main
```

Or with JDK 21 or newer and Bash (no Maven or Node required):

```bash
bash scripts/run.sh
```

`DEMO_PORT` and `DEMO_HOST` configure the demo HTTP listener. The raw TCP cache and mock origin stay on loopback.

## See the cache without the website

After `mvn clean package`, run in one terminal:

```bash
java -cp target/surgeshield-0.1.0-SNAPSHOT.jar com.rahulreigns.surgeshield.CacheServerMain serve 9090
```

In another terminal, repeat:

```bash
java -cp target/surgeshield-0.1.0-SNAPSHOT.jar com.rahulreigns.surgeshield.CacheServerMain get 9090 normal results
```

The first response is `LOADED`, and subsequent requests within the fresh TTL are `FRESH`. This standalone local server uses the same coordinator and a synthetic HTTP origin. It is not a Redis-compatible server. The API is read-through and supports `PING` and `GET tenant key` rather than public PUT/DELETE commands.

## Architecture

```text
Browser (HTML/CSS/JS)
    | HTTP: start a bounded experiment
    v
Main -> Experiment -> concurrent TCP clients
                           |
                     TcpServer (virtual threads)
                           |
                     CacheCoordinator
                       |         |
            TenantCache      singleflight futures
               LRU/TTL       + global/tenant semaphores
                       |         |
                 TokenBucket    HttpOrigin
                                 |
                         SimulatedOrigin (HTTP)
```

There is one workload runner for both the browser and CLI. All reported values come from an executed experiment. The baseline uses the same transport, workload, seed data, TTL and synthetic origin delay, but does not coalesce misses, limit origin work, rate-limit requests or serve stale values.

## Five concepts to understand

| Concept | Implementation |
|---|---|
| LRU and TTL | `TenantCache`: access-order `LinkedHashMap`, `ReentrantLock`, fresh/hard deadlines, active sweep every 100 ms and lazy removal on lookup. |
| Singleflight | `CacheCoordinator`: one future per tenant/key; short registration lock; leader performs origin fetch; followers await the same result. |
| Downstream limits | Global and per-tenant `Semaphore` permits; fail fast when full, rather than queuing unlimited misses. |
| Graceful degradation | `CacheCoordinator`: stale-if-error after eligible failure; separate request-triggered background refresh; 250 ms refresh-attempt cooldown stored on the entry. |
| Ingress limits | `TokenBucket`: synchronized refill and consumption using a monotonic clock. |

### Read path

1. Resolve tenant and validate key; enforce the token bucket in protected mode.
2. Return fresh data immediately.
3. If stale-while-revalidate is enabled and a retained value exists, attempt a background refresh through the same flight registry and return a currently eligible stale value.
4. Otherwise register or join a flight for the tenant/key. The registrant rechecks freshness and acquires tenant then global permits before submitting origin work. Followers do not acquire permits.
5. Fetch outside all storage locks. On success, cache the value before completing the future. On missing/permanent failure, remove retained data. On transient error or overload, each caller independently checks whether stale fallback is permitted and still within the hard deadline.
6. Remove the in-flight entry and release permits even if work fails. A caller timing out or being interrupted does not cancel the shared fetch.

A successful LRU GET updates recency, so the per-tenant lock is exclusive. Hash lookups and single-entry LRU promotion/eviction are average O(1); a full periodic expiration sweep is O(n) for that tenant. A valid entry can be evicted before a non-tail expired entry is swept. The small fixed capacities make a simple scan acceptable for this project.

### Resource bounds and protocol

- Fixed tenant registry (maximum 16); per-tenant cache capacity at most 4096 entries, demo uses 128. Keys: 1–80 ASCII letters/digits/underscore/hyphen. Values: at most 2048 UTF-8 bytes. These are payload limits, not exact JVM memory accounting.
- Maximum 128 active TCP connections. Virtual thread per connection; socket timeout; frame size 4096 bytes.
- Each TCP frame is a four-byte big-endian length followed by UTF-8 text. `PING` returns `PONG`; `GET normal results` returns a status, a tab, and the value. Errors have explicit statuses. This protocol differs from the old V8 protocol.
- Maximum eight active origin operations in demo protected mode, four per tenant. One browser simulation session at a time; 4–64 clients; fixed scenario presets, no arbitrary URLs or unlimited request generation. The demo uses a trusted, small loopback HTTP origin. It is not hardened for malicious external origins or public TCP traffic.
- Stale data is allowed only where configured; serving stale does not extend retention. An immediate stale-while-revalidate response cannot know about a deletion until the refresh discovers it; do not enable it for security-sensitive or strict-freshness data.

## Tests and benchmarks

```bash
# JDK 25 + Maven
mvn clean test
# OR JDK 21+ without dependencies
bash scripts/check.sh
# Reproduce benchmark comparisons (48 clients, three trials)
bash benchmarks/run-benchmarks.sh 48 3
```

See [benchmark report](benchmarks/BENCHMARK_REPORT.md), [raw results](benchmarks/results.csv) and [runtime information](benchmarks/environment.txt). The included measurements were run in the review environment using OpenJDK 21; rerun on your own machine for resume claims. The benchmark script writes separate `local-results.csv` and `local-environment.txt`.

The live demo reports the current experiment, not the archived numbers. It waits for admitted background refreshes before counting backend calls. Successful-response latency is undefined if all requests fail. Throughput is the successful responses per second in a finite local burst, not a production capacity estimate.

## Learning order

Read `TenantCache.java` first, then `TokenBucket.java`, `Origin.java`, `CacheCoordinator.java`, and `TcpServer.java`. The other classes are the HTTP mock/loader, experiment and launchers. `Checks.java` contains runnable tests for the core concepts. Walk through one same-key miss from TCP handler to future completion; then reproduce the stale and overload scenarios yourself.

## Scope and limitations

The core is pure Java, with JUnit 5 only for the Maven test adapter. There is no Spring, React build, third-party runtime dependency, JMH suite, distributed coordination, persistence, replica/shard management, dynamic tenant creation, public cache mutation or authentication/TLS. Deployment beyond the local container requires a protected reverse proxy, authentication/rate limits as appropriate, and further security/load testing. The controlled benchmark assumes a trusted small-response origin; `HttpOrigin` is not a general arbitrary-origin proxy. Fail-fast permit acquisition does not promise fairness or eventual refresh of every key. No production-grade availability or sustained-throughput guarantee is claimed.

See [AUDIT.md](AUDIT.md) for the refactor decisions, verification status and migration notes.
