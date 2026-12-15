# Testing

What is tested where, and how to run it. CI runs all of it on every pull request
([`ci.yml`](../.github/workflows/ci.yml)); SonarQube Cloud gates coverage on new code at 80 %.

| Layer | What | Where | Run |
| --- | --- | --- | --- |
| Unit | Domain rules and adapters in every language: money, IBANs, KYC, sessions, OIDC, saga steps, event handling, SMTP header safety | `*_test.go`, `src/test`, `tests/`, `*.test.tsx` | `make test` |
| Architecture | Hexagonal layers: domain code has no framework imports | `ArchitectureTest` in customer, ledger, payment | `gradle build` |
| Integration (database) | Real PostgreSQL via Testcontainers: accounts, holds under concurrency, transfers, recovery, reviews, service identities | `*IntegrationTest` (JVM); `internal/store` (Go, needs `NOTIFICATION_TEST_DSN`) | `gradle build`; `go test ./...` |
| Integration (Kafka) | Retry and dead-letter topics and DLQ replay against an in-memory Kafka (kfake) | `services/notification-service/internal/broker` | `go test ./...` |
| Contract | OpenAPI (Spectral + OWASP), Protobuf (buf), Avro schemas, generated TypeScript client up to date | `contracts/`, `apps/web-app/src/api` | `make lint-contracts` |
| End-to-end | Browser journey: sign in, KYC, two accounts, demo money, transfer, notification and e-mails; session and CSRF refusals | [`tests/e2e/tests/onboarding.spec.ts`](../tests/e2e/tests/onboarding.spec.ts) | `make e2e` |
| Relay | Outbox connectors running and events reaching Kafka; nothing dead-lettered | E2E job in `ci.yml` | CI |
| Chaos | Ledger outage mid-transfer; Kafka outage during a transfer | [`tests/e2e/tests/chaos.spec.ts`](../tests/e2e/tests/chaos.spec.ts) | `make chaos` |

**Planned:** load and stress tests with k6, a scheduled chaos suite, property-based and mutation
tests, and consumer-driven contract tests (Phase 5).

## Running Go store tests locally

```bash
docker run -d --rm -p 5432:5432 -e POSTGRES_HOST_AUTH_METHOD=trust postgres:18-alpine
cd services/notification-service
NOTIFICATION_TEST_DSN='postgres://postgres@localhost:5432/postgres?sslmode=disable' go test -race ./...
```
