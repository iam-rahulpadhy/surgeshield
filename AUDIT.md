# SurgeShield simplification review

## Original project

The supplied archive contained 55 production Java files (8,239 lines), 16 Java test files (3,817 lines), and 2,328 lines of React/CSS frontend. The existing production sources compiled with OpenJDK 21 using `javac --release 21`. I inspected the repository tree, configuration, main storage and coordination paths, transport/origin, refresh and rate-limit layers, simulation and benchmark paths, UI API wiring, and benchmark report. This is a targeted architecture/correctness review, not a proof that every line or every original test was exhaustively audited.

### Findings

- `CacheConfig`, `CoordinatorConfig`, `ServerConfig`, and `DemoConfig` each had extensive builder configuration. This is useful for a reusable infrastructure product but costly to learn and maintain in a student demo.
- `TenantCache` combined custom linked-list management, defensive payload copies, expiration scans, resource accounting and mutation/load-version tracking. Runtime tenant removal and mutation semantics add real correctness problems unrelated to the read-through showcase.
- The original `CacheCoordinator` maintained a future registry, a refresh executor, a virtual-thread origin executor, counters and a separate permit object. `loadFromOriginBounded` acquired a permit before submitting work and relied on the task's `try (permit)` to release it. Cancellation before the task begins is a potential permit-leak path; this was identified by inspection, not reproduced. The simplified design acquires permits immediately before one task submission and never cancels the shared task because a follower timed out.
- The original live React app calls `/api/simulate` and consumes returned JSON. This is evidence of real simulation plumbing, not evidence that every prior benchmark number is correct. `TrafficVisualizer` had pre-run numerical defaults (e.g. one SurgeShield fetch) that could be mistaken for results. The new interface leaves all result numbers blank until a run succeeds.
- `SimulationRunner` and `SurgeShieldBenchmarkRunner` separately implemented workload orchestration. The previous benchmark report explicitly says that some refresh counts were taken while asynchronous work was still running. The new shared runner waits for admitted work to finish before reporting origin counts. Client timing and refresh-drain timing are separate.
- The original tests are substantial; I did not run their JUnit suite because Maven and JUnit 5 were unavailable here. The rewrite changes APIs and intentionally replaces those tests with a smaller suite. This is not equivalent regression coverage.

## Decisions made for simplicity

This is a scoped replacement, not a drop-in refactor of every old API. Preserved: per-tenant LRU and synchronization, active/lazy TTL, TCP virtual threads, real HTTP origin, per-key CompletableFuture singleflight, global and tenant semaphore limits, stale-if-error, asynchronous refresh, token buckets, measured experiments, Docker and CI.

Removed/simplified:

- Use Java's access-order LinkedHashMap rather than a hand-rolled linked list. Its average lookup and LRU eviction properties are the same, but the implementation is much smaller. Do not claim a custom linked list in the updated CV.
- Fix tenant configuration at startup; no dynamic registration/removal or public mutation API. This eliminates load-token/invalidation version maps and their races. The new wire protocol and internal class APIs are incompatible with the old version.
- Use one per-tenant flight registry protected by a short synchronized section. It contains ordinary HashMaps, not a global ConcurrentHashMap. No lock surrounds origin I/O. The worker count is bounded by acquired permits. No separate queued refresh executor.
- Use fail-fast permit acquisition, with eligible stale fallback on overload. No fairness guarantee or long waiting queue. Background refresh may skip some keys during saturation; later requests can retry after cooldown.
- Keep refresh cooldown in the cache entry rather than a separate backoff map. Remove weighted capacity estimation; use explicit entry and payload limits instead.
- Use exact bounded sample percentiles for the finite experiment instead of a general-purpose concurrent latency histogram. Client status counts and per-tenant summaries are measured by the shared runner; not all original operational counters are retained. The old JMH data and benchmark JSON/CSV are removed rather than reusing results from a different implementation.
- Replace React, Chart.js and Node/Vite build with three static frontend files served from the Java JAR. Five scenario presets, one client-count control and a single results section; no fabricated metrics or duplicated chart pages.

## Verification

- Production code compiled with `javac --release 21`.
- `bash scripts/check.sh` passed all 11 groups, including LRU/TTL boundaries, concurrent operations, tenant isolation, scheduled expiry, controlled singleflight success/failure/retry, follower interruption, global/per-tenant permits, stale policies, refresh/cooldown, token buckets, protocol framing, and real TCP/HTTP comparisons.
- The HTTP demo served the HTML, CSS and JS and returned valid measured JSON for all five scenarios. Invalid client count returned HTTP 400. Standalone TCP CLI returned LOADED then FRESH.
- `node --check src/main/resources/web/app.js` passed.
- Three trials per scenario/mode (30 result rows) executed on the available OpenJDK 21 runtime. See `benchmarks/results.csv` for actual data. These are not the original results and not your own machine's benchmark figures.
- Browser visual/end-to-end verification was attempted but Chromium blocked local navigation in this environment. The frontend is therefore not visually verified in a browser. Maven, JDK 25, Docker and GitHub Actions were not available to execute here; their configuration is included but must be verified locally. No public deployment was attempted.

## Migration into your existing repo

Keep the original branch/ZIP intact. The separately supplied patch was generated against the exact uploaded snapshot. In your existing WSL checkout, use a clean working tree and create a new branch:

```bash
git status --short
git switch -c refactor/simplify-surgeshield
git apply --check /path/to/surgeshield-simplification.patch
git apply /path/to/surgeshield-simplification.patch
git diff --stat
bash scripts/check.sh
mvn clean test
# Then run and inspect the UI locally
docker compose down
docker compose up --build -d
```

If `git apply --check` fails, your current checkout differs from the uploaded snapshot. Do not force it; compare against the separately supplied full replacement ZIP. The patch changes tracked files only; it does not rewrite Git history or automatically commit anything. If you're satisfied after verifying the tests and demo, use `git add -A`, review `git diff --cached --stat`, then `git commit -m "refactor: simplify cache engine and live benchmark demo"`. Push the branch for review, not a forced update to main.

## Interview preparation

You do not have to memorize every line. Understand: why LRU GET needs a write/exclusive lock; how an entry can be stale but not hard-expired; leader/follower registration and cleanup; why semaphores are distinct from token buckets; why the storage lock cannot cover network I/O; and what the measured throughput and P99 do and do not mean. Review and independently modify the implementation before describing it as your own work.
