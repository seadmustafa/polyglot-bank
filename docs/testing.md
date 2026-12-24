# Testing

What is tested where, and how to run it. CI runs all of it on every pull request
([`ci.yml`](../.github/workflows/ci.yml)); SonarQube Cloud gates coverage on new code at 80 %.

| Layer | What | Where | Run |
| --- | --- | --- | --- |
| Unit | Domain rules and adapters in every language: money, IBANs, KYC, sessions, OIDC, saga steps, event handling, SMTP header safety | `*_test.go`, `src/test`, `tests/`, `*.test.tsx` | `make test` |
| Architecture | Hexagonal layers: domain code has no framework imports | `ArchitectureTest` in customer, ledger, payment | `gradle build` |
| Integration (database) | Real PostgreSQL via Testcontainers: accounts, holds under concurrency, transfers, recovery, reviews, service identities; the read side's projection, running balances, cursors and statements | `*IntegrationTest` (JVM); `internal/store` (Go, needs `NOTIFICATION_TEST_DSN`); `services/insights-service/tests` (Python, needs `INSIGHTS_TEST_DSN`) | `gradle build`; `go test ./...`; `uv run pytest` |
| Integration (Kafka) | Retry and dead-letter topics and DLQ replay against an in-memory Kafka (kfake) | `services/notification-service/internal/broker` | `go test ./...` |
| Model | The fraud model's quality gate (AUC, recall and false positives at the review threshold) and product guardrails; the committed model's checksum; golden vectors run through ONNX's reference runtime in Python and through tract in Rust | `ml/fraud-model/tests`, `services/fraud-service/src/model.rs` | `uv run pytest && uv run fraud-model check`; `cargo test` |
| Contract | OpenAPI (Spectral + OWASP), Protobuf (buf), Avro schemas, generated TypeScript client up to date | `contracts/`, `apps/web-app/src/api` | `make lint-contracts` |
| End-to-end | Browser journey: sign in, KYC, two accounts, demo money, transfer, notification and e-mails, account history and this month's statement; session and CSRF refusals | [`tests/e2e/tests/onboarding.spec.ts`](../tests/e2e/tests/onboarding.spec.ts) | `make e2e` |
| Relay | Outbox connectors running and events reaching Kafka; nothing dead-lettered | E2E job in `ci.yml` | CI |
| Reconciliation | Every account's booked balance and active holds in the read side equal the ledger's (Phase 4 exit gate) | [`scripts/reconcile.sh`](../scripts/reconcile.sh), E2E job | `make reconcile` |
| Chaos | Ledger outage mid-transfer; Kafka outage during a transfer; nightly, both under transfer load | [`tests/e2e/tests/chaos.spec.ts`](../tests/e2e/tests/chaos.spec.ts) | `make chaos` |
| Security journeys | Authentication on every customer route, defensive headers, cookie flags and no tokens in the browser, CSRF, another customer's accounts and transfers (IDOR), hostile input, idempotency, logout | [`tests/e2e/tests/security.spec.ts`](../tests/e2e/tests/security.spec.ts) | `make e2e` |
| Performance | k6: fraud scoring over gRPC, transfers with reads, 10,000 browser sessions; then the SLOs and a complete trace (Phase 5 exit gate) | [`tests/perf`](../tests/perf), [`performance.yml`](../.github/workflows/performance.yml) | `make perf` |
| DAST | OWASP ZAP baseline and API scans as a signed-in customer | [`scripts/dast.sh`](../scripts/dast.sh), [`dast.yml`](../.github/workflows/dast.yml) | `make dast` |
| Alert rules | promtool unit tests for the burn-rate alerts; rules match their generator | [`slo.rules.test.yaml`](../platform/observability/rules/slo.rules.test.yaml) | Compose job in CI |
| Deployment | Helm lint, schemas for Kubernetes 1.30 and 1.34, Checkov, admission under the restricted Pod Security Standard | [`scripts/check-helm.sh`](../scripts/check-helm.sh) | `make helm-check` |
| Benchmark | Where fraud scoring spends its time, per feature and model step | [`benches/scoring.rs`](../services/fraud-service/benches/scoring.rs) | `cargo bench` |

**Planned (Phase 6):** property-based and mutation tests, and consumer-driven contract tests.

## Property-based tests

Invariants checked against generated inputs rather than a few examples. Each runs in the
service's normal test command, so CI runs them on every change.

| Service | Tool | Properties |
| --- | --- | --- |
| fraud-service | proptest ([`tests/properties.rs`](../services/fraud-service/tests/properties.rs)) | Rules score never falls as the amount grows; a missing device adds exactly 0.2; features are finite; the model always returns a probability; velocity matches a brute-force count |
| edge-gateway | Go fuzzing ([`redirect_fuzz_test.go`](../services/edge-gateway/internal/auth/redirect_fuzz_test.go)) | No return path, however crafted, redirects off the app's origin after sign-in |
| notification-service | Go fuzzing ([`frame_fuzz_test.go`](../services/notification-service/internal/push/frame_fuzz_test.go)) | No notification text can split a server-sent event or inject one of its own |
| insights-service | Hypothesis ([`test_properties.py`](../services/insights-service/tests/test_properties.py)) | Cursors round-trip and reject anything forged; months tile time; entry ids are stable and never collide |
| ledger-service | Generated JUnit cases ([`MoneyAndIbanPropertiesTest.java`](../services/ledger-service/src/test/java/io/github/seadmustafa/polyglotbank/ledger/domain/MoneyAndIbanPropertiesTest.java)) | Money arithmetic is exact and reversible; every account number gets a valid IBAN that any single typo invalidates |
| web-app | fast-check ([`properties.test.ts`](../apps/web-app/src/properties.test.ts)) | IBAN grouping only adds spaces; money keeps every digit; recent months are consecutive |

Go fuzz tests run their seeds in `go test`; to search further, run for example
`go test -run '^$' -fuzz=FuzzReturnTo -fuzztime=1m ./internal/auth`. Inputs that once failed are
kept under `testdata/fuzz` and replayed on every run. The ledger's cases come from a fixed seed
without shrinking, because jqwik does not yet support JUnit 6.

## Mutation tests

A mutation test changes the code on purpose (a `>` becomes `>=`, a constant changes, a branch
goes) and runs the tests again; a change that no test notices is a gap.
[`mutation.yml`](../.github/workflows/mutation.yml) runs weekly and on every pull request that
touches the mutated code.

| Code | Tool | Score when added | Gate |
| --- | --- | --- | --- |
| fraud-service scoring and features (`src/lib.rs`, `src/features.rs`) | cargo-mutants | 105 viable mutants, all caught | 95% |
| web-app formatting and activity logic | Stryker | 44 mutants, all killed | 90% |

Writing them found two gaps, both now covered: no test checked that only an approved transfer
makes a payee known to the fraud history, and no test checked the KYC labels for documents
awaited and in review. The JVM services are not mutation-tested: PIT's JUnit plugin does not
support JUnit 6 yet.

## Consumer-driven contract tests

Each consumer of events writes down what it needs in
[`contracts/consumers`](../contracts/consumers): the event types it reads and the fields, with
their types, that it uses. Both sides are checked against those files:

- **Consumer:** the consumer's own tests run every example in its contract through its real parser
  ([`contract_test.go`](../services/notification-service/internal/notify/contract_test.go),
  [`test_contract.py`](../services/insights-service/tests/test_contract.py)).
- **Producer:** after the end-to-end journeys, every event that customer, ledger and payment
  services published is checked against every consumer's needs
  ([`verify-contracts.py`](../scripts/verify-contracts.py)). A producer that renames or drops a
  field a consumer reads fails the build, even if its own tests pass. Event types the journeys do
  not reach (a rejected KYC, a released hold) are reported as unverified.
- **The contracts themselves:** the docs job checks that each example meets its own requirements.

This follows the idea of Pact's message contracts without a broker: the contracts live next to
the code, and the producer check runs on real events instead of on a simulation.

## Performance

The k6 scripts in [`tests/perf`](../tests/perf) load the running stack; the SLOs, not the scripts,
decide whether the run passed ([slos.md](slos.md)).

| Script | Load | Profile `ci` (pull requests) | Profile `full` (nightly) |
| --- | --- | --- | --- |
| `fraud.js` | `ScoreTransfer` over gRPC at a constant rate, one call in ten a retry of a recent transfer id | 500 a second for 2 minutes | 1,000 a second for 10 minutes |
| `transfers.js` | Signed-in customers sending transfers and reading accounts, history and transfers | 10 transfers and 30 reads a second for 3 minutes, after a 30 s warm-up that is not judged | 50 and 150 a second for 15 minutes, after a 3-minute warm-up that climbs from 5 to 50 transfers a second |
| `sessions.js` | Browser sessions signed in through the real OIDC flow, then browsing | 500 sessions | 10,000 sessions |

`PROFILE=smoke` runs each for seconds, to prove a script works. Every script has thresholds of its
own as an early warning, and writes its summary to `tests/perf/results/`.

```bash
make up-all
make perf                       # all three, then check-slos (2 hours with PROFILE=full) and check-traces
PROFILE=smoke make perf-fraud   # one script, quickly
SLO_WINDOW=2h make check-slos   # judge the last two hours
```

The scripts run with a local `k6` if there is one, otherwise in the `grafana/k6` container. Sign-ins
come from addresses in the 198.18.0.0/15 benchmarking range through `X-Forwarded-For`, so the
gateway's per-address sign-in limit behaves as it would for real customers on separate networks.

## Running Go store tests locally

```bash
docker run -d --rm -p 5432:5432 -e POSTGRES_HOST_AUTH_METHOD=trust postgres:18-alpine
cd services/notification-service
NOTIFICATION_TEST_DSN='postgres://postgres@localhost:5432/postgres?sslmode=disable' go test -race ./...
```

## Running the read-side tests locally

```bash
docker run -d --rm -p 5432:5432 -e POSTGRES_HOST_AUTH_METHOD=trust postgres:18-alpine
cd services/insights-service
INSIGHTS_TEST_DSN='postgresql://postgres@localhost:5432/postgres?sslmode=disable' uv run pytest
```

Without `INSIGHTS_TEST_DSN` the database tests are skipped and coverage falls below the gate.
