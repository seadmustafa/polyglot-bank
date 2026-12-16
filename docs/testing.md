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
| Chaos | Ledger outage mid-transfer; Kafka outage during a transfer | [`tests/e2e/tests/chaos.spec.ts`](../tests/e2e/tests/chaos.spec.ts) | `make chaos` |

**Planned:** load and stress tests with k6, a scheduled chaos suite, property-based and mutation
tests, and consumer-driven contract tests (Phase 5).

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
