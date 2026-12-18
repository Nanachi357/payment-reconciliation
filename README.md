# Payment reconciliation

The provider confirms two payments, but the operator sees only one local credit.
How can the operator recover the missing credit while the first webhook may be
delivered again? This Kotlin/Spring demo uses an independent HTTP provider simulator
to reproduce that situation: the first webhook is delivered twice, the second never
arrives, and the operator reconciles the provider statement. The journal total in
euro cents is **1250 → 2500 → 2500** after two reconciliation runs.

At Swapter I worked on Kotlin services that reconciled pending TRON deposits against
blockchain data. One concern was recognizing a transaction that could be encountered
through more than one processing path. This independent project explores a related
problem with a simulated payment provider: how can an operator recover a missing
credit when webhook delivery is unreliable?

The HTTP statement, HMAC webhooks, Spring Boot, SQL constraints and advisory locks
are implementation choices for this synthetic example. The demo and checks below
use synthetic EUR payments and a local simulator.

## Toolchain

JDK 21, Gradle Wrapper 8.9, Kotlin 2.1.21, Spring Boot 3.5.8,
PostgreSQL 16.11, Flyway (Boot-managed), JUnit 5 and Testcontainers 1.21.3.
See [Spring Boot requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html).
Use the wrapper rather than a globally installed Gradle.

## Run

Requirements: JDK 21, Docker Desktop with Linux containers, PowerShell 7 for the demo.
First use downloads Gradle, Maven dependencies and PostgreSQL/Temurin Docker images.
No paid service is required. Docker images package the host-built jars.

```powershell
.\gradlew.bat :app:test :app:bootJar :provider:bootJar
Copy-Item .env.example .env
docker compose up --build -d
.\scripts\demo.ps1
```

App: http://localhost:5631. Provider: http://localhost:5632.
Services bind to loopback by default. Configure HOST_BIND, APP_PORT and PROVIDER_PORT in `.env`.
Pass matching `-AppUrl` and `-ProviderUrl` to the demo if changed.
The public demo signing key is a fixture, supplied through Compose environment;
for host execution set DEMO_SIGNING_KEY explicitly. Use synthetic data only.
Both PostgreSQL services are internal to this Compose network.

The exact fixture demo requires fresh volumes. For a new clean run, stop the
previous project and start an isolated project with a new name:

```powershell
docker compose stop
$env:COMPOSE_PROJECT_NAME='payment-reconciliation-fresh'
docker compose up --build -d
.\scripts\demo.ps1
```

Use a new project name for each fresh run. Volumes persist after stop/down.
`docker compose down` stops the selected project without deleting its volumes.

## Contracts and data

[OpenAPI](contracts/openapi.json) contains registration, webhook and reconciliation
examples. `POST /reconciliation-runs` runs synchronously and returns counters for
that pass: `scanned`, `credited`, `already_credited`, `exceptions`.
Independent inputs live under [fixtures](fixtures/). The webhook fixture contains
literal UTF-8 bytes without a BOM or final newline, matching the specified HMAC vector.

The app database is authoritative for expected amounts, receipts and credits.
The provider database is authoritative for immutable settlement confirmations;
delivery never creates or changes the provider statement. Each database has its
own Compose volume and migration location. The simulator signs the exact bytes
it sends; the app verifies them using a constant-time standard comparison before
JSON parsing. Amounts must be JSON integers in 1..1,000,000,000.

## Commit boundary and retry

[PaymentService.webhook](app/src/main/kotlin/demo/payments/PaymentService.kt) is a Spring transaction. It commits credit, settled state
and receipt together before returning HTTP success. A lost response can be retried
with the same event ID; the committed receipt produces `duplicate`. Different event
IDs for the same confirmation produce `already_credited`. Conflicting business
fields produce a durable exception rather than changing an existing credit.
Delivery may repeat; the database invariants protect the recorded credit.

The receipt's `event_id` identifies a delivery. It cannot alone prevent a second
credit when the provider sends a new event ID or reconciliation finds the same
confirmation without any event ID. The [SQL migration](app/src/main/resources/db/app/V1__payments.sql)
therefore has separate unique constraints on `credits.payment_id` and
`credits.provider_ref`. Both channels call the same `credit` operation, validate all
business fields and preserve the source of the first successful credit.

PostgreSQL transaction advisory locks protect each event, payment and provider
reference across application instances. [PaymentLocks](app/src/main/kotlin/demo/payments/PaymentLocks.kt)
uses separate namespaces and stable SHA-256-derived 60-bit keys. Each transaction
acquires its entire distinct key set in ascending order before writing, including
all payment/reference keys of a reconciliation page. Collisions add waiting without
weakening uniqueness. Independent payments can progress while conflicting operations
wait; SQL UNIQUE constraints remain the final guards.

The [concurrency tests](app/src/test/kotlin/demo/payments/PaymentFlowTest.kt) verify
actual PostgreSQL advisory waiting, independent progress, shared identities and
reversed overlapping pages. The opt-in [comparison with the original global lock](docs/concurrency-benchmark.md)
reports HTTP throughput, latency and SQL invariants for four workload profiles. It is
separate from CI and does not impose performance thresholds on correctness tests.
The provider's separate snapshot-sequence lock is unchanged.

The latest single-session comparison uses four frozen JARs with identical SHA-256
before and after all 72 measured series. At 16 clients, independent-payment median
throughput increased from 114.5 to 580.7 requests/s. There are regressions: independent
traffic at one client fell from 45.8 to 39.6 requests/s, and single-hot-payment traffic
at 16 clients fell from 233.5 to 195.2 requests/s. Mixed-profile reconciliation at one
webhook client also increased from 577.2 to 603.2 ms. The full report records ranges,
p50/p95, separate reconciliation timings and artifact-integrity evidence. These are
local synthetic results, not a forecast of production capacity.

Deployment requires stopping/draining all settlement writers before changing lock
protocols. Old global-lock and granular-lock application instances must never share
the same database concurrently; use the same stop/drain procedure when reverting.
There is no runtime API switch. No database transaction spans provider HTTP calls.
Payment state and credit are read using a single SQL snapshot.

## Reproduce a response lost after commit (P6)

This is separate from the two-payment demo and uses isolated Testcontainers databases:

```powershell
.\gradlew.bat :app:test --tests "demo.payments.PaymentFlowTest.lostWebhookResponseAfterCommitIsSafelyRetried" --rerun-tasks --console=plain
```

On Linux use `bash ./gradlew` with the same arguments. Expected result: one passing
test. In [PaymentFlowTest](app/src/test/kotlin/demo/payments/PaymentFlowTest.kt),
`lostWebhookResponseAfterCommitIsSafelyRetried` sends saved bytes and their signature
through a [test-only loopback proxy](app/src/test/kotlin/demo/payments/LostWebhookResponseProxy.kt).
The proxy consumes the full upstream `200 {"result":"credited"}` response, then
closes the sender connection without sending even response headers. The raw TCP
sender receives EOF/reset rather than an HTTP status; it has no automatic retry.
An [application-side test filter](app/src/test/kotlin/demo/payments/WebhookDeliveryProbe.kt)
asserts exactly one actual arrival before the manual retry.

Before retrying, a new physical JDBC connection reads one receipt with original
result `credited`, one credit of 1250 with source `webhook`, and payment state
`settled`. Only then does the test resend the same bytes, signature and IDs to the
app endpoint and expect `200/duplicate`. Receipt/credit counts, row ID, timestamps,
amount, source and state remain unchanged. Both checkpoint snapshots appear in the
JUnit XML/HTML output. The existing SQL-trigger rollback test separately verifies
the opposite outcome before commit: no changes, then a successful credit on retry.

## Reconciliation and pagination

The provider URL is configured with PROVIDER_URL (default http://localhost:5632
for host execution; Compose supplies its internal service address). Configure
RECONCILIATION_PAGE_SIZE in `.env`, default 2, range 1..100.

Every run starts with `after=0`. The first response captures `snapshot_max`; each
following request keeps that same bound and advances using `next_after`. New
settlements belong to the next run. Provider inserts allocate sequences under a
transaction lock so lower sequences cannot commit late into an existing snapshot.
Sequence gaps are allowed. The client rejects malformed observations, changed
snapshots, repeated/regressive sequences or cursors, and premature terminal pages.

The entire page is validated before any writes. Each page then commits in a single
database transaction through `PaymentService.reconcilePage`. No database lock is
held while waiting for HTTP. Counters advance after commit. If the provider page
is unavailable/invalid or a page transaction fails, HTTP 503 returns:

```json
{"error":"provider_unavailable","incomplete":true,"summary":{"scanned":2,"credited":2,"already_credited":0,"exceptions":0}}
```

Earlier committed pages remain. Retry rereads from zero and recognizes existing
credits. Business discrepancies count as exceptions and do not stop the run;
identical diagnostic history is not duplicated. A later run rechecks current
payment state even when an earlier webhook or statement produced an exception.

## Verification

`PaymentFlowTest` starts the real app and simulator on random HTTP ports with two
independent PostgreSQL Testcontainers. It checks P1, a simulator-signed first P2
webhook, full P2, the literal HMAC vector, semantic duplicates, conflict diagnostics,
and business discrepancies. It also checks ten simultaneous deliveries racing
with reconciliation, multi-page recovery, fixed snapshots, protocol failures,
and rollback under database trigger failures. A test-only HTTP proxy forwards
ordinary statement requests to the real simulator and injects deterministic faults
for failure tests. Test reports: `app/build/reports/tests/test/index.html`.
The separate P6 proxy drops a webhook response after commit on the sender → app
path. Local verification passed all 44 tests, including P6, plus two separate
executions of the eight targeted concurrency checks with `--rerun-tasks`. Measured
conditions and results are recorded in the [concurrency experiment](docs/concurrency-benchmark.md).
P6 before/after database snapshots are included in the JUnit XML and HTML output.

The demo script reads the journal with SQL at all three checkpoints: one credit
of 1250, two credits of 2500, and the same two credits after replay. It also checks
that the two credit sources remain webhook and reconciliation. This is a single
confirmation journal. Only EUR full payments are credited. Cards, refunds, fees,
authentication and production deployment are outside this demo.

## CI and interview route

[GitHub Actions](.github/workflows/ci.yml) runs on push, pull request and manual
dispatch with Ubuntu, Docker and JDK 21. It invokes the repository wrapper:

```bash
bash ./gradlew :app:test :app:bootJar :provider:bootJar --console=plain
```

Tests create two PostgreSQL containers and supply their own fixture signing key;
the job needs no `.env`, existing Compose volumes or application secrets. A failing
test/build fails the job. Available JUnit XML and HTML reports are uploaded even on
failure. The workflow follows the [official Gradle Actions guide](https://docs.github.com/en/actions/tutorials/build-and-test-code/java-with-gradle).
The workflow publishes JUnit XML and HTML as the `payment-test-reports` artifact.

For a short IDE walkthrough, follow `PaymentController.webhook` →
`PaymentService.webhook` / `credit` → the SQL migration → the P6 test and independent
JDBC snapshots → `ReconciliationService.run` / `PaymentService.reconcilePage`.
For the concurrency trade-off, continue through `PaymentLocks`,
`granularLocksAllowIndependentPaymentWhileConflictingWebhookWaits` and
`overlappingPagesInReverseOrderDoNotDeadlockOrDoubleCredit`, then inspect the
[measured comparison](docs/concurrency-benchmark.md).
If no webhook arrives, the operator runs `POST /reconciliation-runs` and checks
`GET /payments/{id}` for `settled` with source `reconciliation`, or `GET /exceptions`
for a mismatch. The provider confirmation exists independently of delivery.
