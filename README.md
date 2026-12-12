# Polyglot Bank

**One bank, five languages, every choice justified.**

[![CI](https://github.com/seadmustafa/polyglot-bank/actions/workflows/ci.yml/badge.svg)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/ci.yml)
[![Security](https://github.com/seadmustafa/polyglot-bank/actions/workflows/security.yml/badge.svg)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/security.yml)
[![CodeQL](https://github.com/seadmustafa/polyglot-bank/actions/workflows/codeql.yml/badge.svg)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/codeql.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

Polyglot Bank is an open reference implementation of a retail bank built as microservices in
**Rust, Go, Java, Kotlin and Python**, with a **React + TypeScript** front end. Each language owns
the workload it is best at, and the repository ships the evidence (a test, a benchmark or a
contract) that proves why.

It demonstrates, end to end and with tests: an orchestrated **saga** for money transfers, the
**transactional outbox** and **inbox** patterns, **CQRS**, **hexagonal architecture**, a
double-entry ledger, idempotent APIs, and a DevSecOps pipeline with SonarQube, SAST, SCA, DAST,
signed images and SBOMs.

> Status: **Phase 2 (walking skeleton)**. Sign in, verify your identity and open an account,
> end to end. Business features land phase by phase; see the [roadmap](#roadmap).

## Architecture

```mermaid
flowchart TB
    web["Web app<br/>React + TypeScript"]
    gw["Edge gateway (BFF)<br/>Go"]
    kc["Keycloak<br/>OIDC, MFA, WebAuthn"]
    cust["Customer service<br/>Kotlin"]
    pay["Payment service<br/>Java (saga orchestrator)"]
    led["Ledger service<br/>Java (double entry)"]
    ins["Insights service<br/>Python (CQRS read side)"]
    fraud["Fraud service<br/>Rust"]
    kafka[["Kafka + Schema Registry<br/>outbox relayed by Debezium"]]
    notif["Notification service<br/>Go"]
    ml["Fraud ML pipeline<br/>Python"]

    web -->|HTTPS, session cookie| gw
    gw -->|OIDC| kc
    gw -->|REST| cust & pay & led & ins
    pay -->|gRPC, 50 ms deadline| fraud
    cust -.-> kafka
    pay -.-> kafka
    led -.-> kafka
    fraud -.-> kafka
    kafka -.-> ins
    kafka -.-> notif
    kafka -.-> ml
    ml -. ONNX model .-> fraud
```

Solid arrows are synchronous calls; dotted arrows are events through Kafka. Every service has its
own PostgreSQL database, sends OpenTelemetry traces and metrics, and reads secrets from Vault.
More detail: [docs/architecture.md](docs/architecture.md).

## Why each language

| Service | Language | Why this language here | Evidence in the repo |
| --- | --- | --- | --- |
| [edge-gateway](services/edge-gateway) | Go | Thousands of concurrent connections in a few KB each; a static binary that starts in milliseconds | Load test with 10,000 sessions and a memory profile (Phase 5) |
| [customer-service](services/customer-service) | Kotlin | Sealed classes make an illegal KYC transition a compile error | [`KycStatus`](services/customer-service/src/main/kotlin/io/github/seadmustafa/polyglotbank/customer/domain/KycStatus.kt) and its tests |
| [ledger-service](services/ledger-service) | Java | Mature transactions, row locks and exact `BigDecimal` money | [`Money`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/domain/Money.java); concurrency test (Phase 3) |
| [payment-service](services/payment-service) | Java | Saga state and its outbox row must commit in one local transaction | Chaos test that kills the ledger mid-saga (Phase 3) |
| [fraud-service](services/fraud-service) | Rust | Sits on every transfer, so tail latency matters: no GC pauses, memory safety, native ONNX | p99 benchmark against a 15 ms budget (Phase 3) |
| [notification-service](services/notification-service) | Go | Fan-out to many long-lived browser connections maps onto goroutines | Load test with 10,000 open SSE streams (Phase 5) |
| [insights-service](services/insights-service) | Python | Aggregation, categorisation and reporting: the data ecosystem lives here | Projection rebuild matches ledger totals (Phase 4) |
| [web-app](apps/web-app) | TypeScript | Typed clients generated from OpenAPI catch contract drift at compile time | Contract and Playwright tests (Phase 2) |

## Repository layout

```text
apps/web-app/            React + TypeScript (pnpm, Vite, Vitest)
services/
  edge-gateway/          Go          :8080
  customer-service/      Kotlin      :8081
  payment-service/       Java        :8082
  ledger-service/        Java        :8083
  fraud-service/         Rust        :8084
  insights-service/      Python      :8085
  notification-service/  Go          :8086
libs/go-platform/        Shared Go runtime: HTTP server, health probes, config (used by both Go services)
contracts/               OpenAPI 3.1, Protobuf (buf), Avro event schemas
platform/                Docker Compose, Keycloak realm, Postgres, Kafka and Vault init
docs/                    Architecture notes and decision records (ADRs)
.github/workflows/       CI, security, CodeQL and image pipelines
```

## Quick start

Prerequisites: Docker with Compose v2, GNU Make and OpenSSL. Building services locally also needs
JDK 25 and Gradle 9.9, Go, Rust (stable), Python 3.13 with [uv](https://docs.astral.sh/uv/), and
Node 24 with pnpm.

```bash
make env       # once: writes .env with a random value for every secret
make up        # Postgres, Kafka, Schema Registry, Debezium, Keycloak, Vault, Grafana, Mailpit
make up-all    # the same plus every service, built from source
make test      # every service's test suite
make help      # all targets
```

| URL | What |
| --- | --- |
| http://localhost:5173 | Web app (with `make up-all`) |
| http://localhost:8080/health/ready | Edge gateway readiness |
| http://localhost:8180 | Keycloak (admin password in `.env`) |
| http://localhost:3000 | Grafana: traces, metrics, logs |
| http://localhost:8025 | Mailpit: every email the platform sends |

All ports bind to `127.0.0.1` only.

**Try it:** run `make up-all`, open http://localhost:5173, choose **Sign in**, then **Register** on
the Keycloak page. Verification emails land in Mailpit. Keycloak asks you to set up a one-time
password app at first sign-in. Then verify your identity (the stub provider approves every
document whose id does not end in `e` or `f`) and open a TRY or EUR account.

`make e2e` runs the same journey in a real browser with Playwright.

> **Gradle wrapper:** the repository does not yet include `gradlew`. Run `gradle wrapper
> --gradle-version 9.9.4` once and commit the result, or use Gradle 9.9 directly. CI pins the same
> version.

## Quality and security

Every pull request runs:

- **Build and tests** for all five languages, with coverage (Go, Rust, Python, TypeScript, JVM).
- **SonarQube Cloud** quality gate across the monorepo (enabled once `SONAR_TOKEN` is set).
- **SAST:** CodeQL (security-extended) for every language, Semgrep (OWASP Top 10, secrets,
  Dockerfiles, Actions), gosec, Bandit, clippy, eslint-plugin-security.
- **SCA:** Trivy, govulncheck, cargo-deny, pip-audit, pnpm audit, Dependency Review; Dependabot
  keeps everything current.
- **Secrets:** gitleaks on the full history.
- **Infrastructure:** Checkov and hadolint; the local platform must boot and pass health checks.
- **Contracts:** Spectral with the OWASP API Security ruleset, buf lint, Avro validation.
- **Images:** distroless or non-root, scanned by Trivy, CycloneDX SBOM, and on `main` pushed to
  GHCR with build provenance and a keyless cosign signature.

To turn on the SonarQube Cloud gate in a fork or a copy: sign in at sonarcloud.io with GitHub,
import the repository (free for public projects), create a token under **My Account → Security**,
and save it as the `SONAR_TOKEN` repository secret. Without it the job skips the scan and says so.

DAST (OWASP ZAP), Schemathesis fuzzing, k6 performance tests and chaos tests join the pipeline as
the APIs they exercise are built. Report vulnerabilities as described in [SECURITY.md](SECURITY.md).

## Roadmap

| Phase | Delivers | Status |
| --- | --- | --- |
| 1. Foundations | Monorepo, contracts, local platform, CI with SonarQube and security scans; a runnable service in every language | Done |
| 2. Walking skeleton | Sign-up, KYC, open an account, see the balance (gateway, customer, ledger, web app) | In progress |
| 3. Transfer saga | Payment saga, fraud scoring, outbox and inbox, notifications, concurrency and chaos tests | Planned |
| 4. Read side and ML | Insights projections, history and statements; fraud-model training and ONNX hand-over | Planned |
| 5. Hardening | Performance suite, chaos, DAST and pentest report, Helm on Kubernetes, SLO dashboards | Planned |
| 6. Documentation | C4, ER, sequence diagrams and user journeys for every service | Planned |

Design decisions are recorded in [docs/adr](docs/adr).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Issues and pull requests are welcome.

## License

[MIT](LICENSE)
