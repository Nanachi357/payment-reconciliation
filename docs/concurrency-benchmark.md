# Global versus granular transaction locks

## Reproduce

Opt-in Windows experiment, separate from CI. Requires JDK 21, Docker, PowerShell 7,
Python 3.11 standard library. Build candidate jars, then run:

```powershell
.\gradlew.bat :app:bootJar :provider:bootJar
.\scripts\benchmark.ps1
```

The wrapper holds the machine-wide exclusive temporary coordination lock for setup,
measurement and cleanup. It never deletes the lock file. Only containers and anonymous
volumes created by this invocation are removed. Baseline sources come from git archive
6549e911f9c4a8d44bf22b330aeea0831f3b01d2 under ignored build/benchmark-20261217/baseline; the working
copy is never switched. Four temporary PostgreSQL 16.11 databases and four JVMs capped
at 192 MiB heap use random loopback ports. Both app pools: 16; page size: 2.

## Expected SQL before measurement

Registration and simulator setup precede timing. Each batch resets only its isolated
DBs. Every amount is 1250 EUR cents. Both variants use identical serialization/HMAC.

| Profile | Webhook attempts | Receipts | Credits | Sum,cents | Settled | Exceptions |
|---|---:|---:|---:|---:|---:|---:|
| Independent unique payments/events/refs | 64 | 64 | 64 | 80000 | 64 | 0 |
| 16 payment cohorts, 2 events/payment, each twice | 64 | 32 | 16 | 20000 | 16 | 0 |
| Webhooks 0..63, statement 32..95 | 64 + one reconciliation | 64 | 96 | 120000 | 96 | 0 |
| One hot payment, 32 events, each twice | 64 | 32 | 1 | 1250 | 1 | 0 |

Mixed has 32 overlapping and 32 statement-only operations; either source may win.
These consistent inputs expect HTTP 200 and zero business conflicts. Changed business
fields are tested separately by correctness tests. The sender has no automatic retry.

## Boundaries

Webhook clients: 1, 4, 16; reconciliation has a separate single worker. Each combination
has one warmup and three measured repeats. Order alternates global/granular,
granular/global, global/granular. HTTP latency includes complete response consumption.
Registration, SQL verification and startup are excluded. Webhook throughput uses webhook
batch wall time; reconciliation HTTP duration is separate. Each row records attempts,
successes, unique credits, SQL totals, requests/s, nearest-rank p50/p95, errors, timeouts,
40P01 occurrences and retries. Raw results and logs stay under ignored build/benchmark-20261217.
Each batch has a 60-second deadline; failure cancels queued requests, with active HTTP
calls bounded by their 20-second timeout. Startup and cleanup are also bounded.

A controlled baseline probe holds the global lock in an independent SQL session,
observes an ungranted advisory lock in pg_locks for a webhook, then releases it and
verifies credited. This proves blocking, not that all HTTP costs come from locking.

## Measured results - 2026-12-17

One uninterrupted invocation ran all four profiles, with one immutable global app,
global provider, granular app and granular provider JAR throughout. There is no append
or partial-profile mode. An existing output directory is rejected; failed runs must
use a fresh output directory. Before JVM startup the harness copies all four JARs into
its run-owned frozen directory and marks them read-only. It asserts SHA-256 equality
after measurement and cleanup, then verifies 72 unique series and 4608 webhook attempts
before writing completion.json. No JAR was rebuilt between profiles.

Historical 16 December data remain unchanged and were also archived completely in
ignored build/benchmark-20261216-archive.zip. They are not combined with this run.

Every cell below uses three measured repeats. RPS and reconciliation show median
(minimum-maximum); p50/p95 cells are medians of per-run percentiles, not pooled values.
All 72 series satisfied their expected SQL; all 4608 measured webhook attempts returned
HTTP 200. Errors, timeouts, PostgreSQL 40P01 and sender retries were all zero.

| Profile | Clients | Global req/s (range) | Granular req/s (range) | Global p50/p95 ms | Granular p50/p95 ms |
|---|---:|---|---|---|---|
| independent | 1 | 45.8 (36.2-48.1) | 39.6 (32.7-41.5) | 14.8/38.1 | 28.2/42.2 |
| independent | 4 | 120.4 (119.7-123.8) | 194.9 (181.5-199.9) | 32.5/45.9 | 14.4/34.5 |
| independent | 16 | 114.5 (106.8-117.9) | 580.7 (562.4-591.2) | 126.3/157.7 | 20.9/35.5 |
| duplicates | 1 | 50.5 (46.7-54.7) | 41.9 (32.5-42.1) | 12.4/54.4 | 20.2/57.3 |
| duplicates | 4 | 177.2 (149.7-199.4) | 190.4 (188.7-191.2) | 19.2/46.7 | 16.5/33.8 |
| duplicates | 16 | 211.6 (200.3-222.1) | 511.2 (449.0-632.5) | 65.0/94.8 | 22.6/52.7 |
| mixed | 1 | 43.0 (42.5-53.0) | 50.0 (41.0-51.1) | 25.7/36.9 | 14.3/35.1 |
| mixed | 4 | 106.8 (105.9-107.0) | 225.2 (212.7-266.3) | 35.9/54.0 | 12.3/34.4 |
| mixed | 16 | 117.4 (103.0-123.5) | 559.3 (499.6-574.3) | 125.2/148.5 | 19.9/45.2 |
| single-hot | 1 | 50.9 (46.5-60.8) | 55.0 (44.2-60.4) | 19.1/38.0 | 14.5/37.3 |
| single-hot | 4 | 198.8 (187.0-203.0) | 167.5 (149.1-176.1) | 15.9/35.3 | 21.8/38.1 |
| single-hot | 16 | 233.5 (220.3-236.5) | 195.2 (191.1-197.4) | 58.6/81.4 | 73.0/111.2 |

Reconciliation duration, separately measured in mixed:

| Clients | Global ms (range) | Granular ms (range) |
|---:|---|---|
| 1 | 577.2 (575.2-585.1) | 603.2 (588.9-629.8) |
| 4 | 800.7 (781.6-820.5) | 596.4 (564.4-659.0) |
| 16 | 911.7 (883.9-1012.9) | 569.1 (509.7-579.1) |

## Frozen artifact integrity

The before and after manifests are equal for all four artifacts:

| Artifact | SHA-256 before and after |
|---|---|
| global-app | `87c490c8cae0ec8c0e4bbba0876cb24cb412f7adaa8fcc1f100d0fb2029ec57f` |
| global-provider | `8a553cf4f841febbaa01264b1620fd846e7b01b08eaf4b8c11b6c907c587bba4` |
| granular-app | `d823be07f85a0e4d4710dc2c5e6b49c11e8770dd8c4147c512fb6a99c61223f0` |
| granular-provider | `cffb51d6b3f9faaba84b2ea8c2a52c62c41e6672099aa0e0bf00fbe4c73c6b7f` |

Environment: Windows-10-10.0.26300-SP0; openjdk version "21.0.8" 2025-07-15 LTS; Docker 28.3.2; CPU=32 Memory=16620044288. Pool=16; page=2; JVM heap cap=192 MiB each.

## Interpretation

Keep the granular candidate for this tested independent/concurrent use case: fresh
C16 independent throughput is 5.07x global and mixed throughput is 4.76x. Their measured
ranges are separated across the three repeats. This supports the extra complexity
for independent concurrent payments, alongside the correctness tests. It does not
establish a universal speedup or production capacity.

- independent, 1 clients: 45.8 to 39.6 requests/s (-13.7%).
- independent, 16 clients: 114.5 to 580.7 requests/s (+407.0%).
- mixed, 16 clients: 117.4 to 559.3 requests/s (+376.5%).
- single-hot, 16 clients: 233.5 to 195.2 requests/s (-16.4%).

A narrower advisory lock can benefit independent concurrent payments, but adds SQL
round trips and does not remove serialization for a shared hot payment. Consider
reconciliation duration separately. These short local batches include SQL/HTTP,
JIT, scheduling and Docker Desktop networking costs; ranges are descriptive, not
confidence intervals or production capacity predictions. The global wait probe
establishes advisory blocking without attributing every HTTP cost to that wait.
The mixed-profile reconciliation median at one webhook client also regresses from
577.2 to 603.2 ms; its complete ranges are reported separately above.

## Correctness and rollout

Before modification the baseline passed 36 tests. The candidate passed 44 tests and
both service builds; eight targeted concurrency tests also passed two extra executions.
P6 response loss and rollback remain covered. An isolated zero-credit mutation was
also actually rejected (expected one credit, observed zero). That deliberately failing
negative control is separate from the green 44-test suite; it demonstrates that the
valid same-event race rejects HTTP 200/credited without a persisted credit. A deterministic test holds protection
for A, verifies an independent B completes, and observes conflicting A waiting.

[PaymentLocks](../app/src/main/kotlin/demo/payments/PaymentLocks.kt) derives stable
60-bit SHA-256 keys from UTF-8 IDs with separate high-bit event/payment/ref namespaces.
Every transaction acquires its complete distinct key set in ascending order before
writes. A page takes the union for all observations, including reverse order overlap.
Hash collisions add waiting, never weaker protection; SQL UNIQUE remains final.
The common total order avoids application advisory-lock cycles. No transaction spans
provider HTTP. Stop/drain old writers before starting the new protocol on the same
database: old global and new granular locks do not coordinate. The benchmark uses
isolated databases, and the production API has no protocol switch.

Interview route: global bottleneck -> PaymentLocks and PaymentService -> SQL UNIQUE
constraints -> deterministic concurrency/P6 tests -> the tables above and their limits.
