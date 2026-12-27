<!-- markdownlint-disable MD041 -->
<a id="top"></a>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/hero-dark.svg">
  <img src="docs/diagrams/hero-light.svg" width="880" alt="Polyglot Bank: a small digital bank built the way large systems are built. Services in Go, Rust, Java, Kotlin, Python and TypeScript.">
</picture>

# Polyglot Bank

A reference digital bank built from microservices in six languages, to show how sagas, the
outbox, CQRS and hexagonal architecture fit together in code you can run, test and read.

[![CI](https://github.com/seadmustafa/polyglot-bank/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/ci.yml)
[![Security](https://github.com/seadmustafa/polyglot-bank/actions/workflows/security.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/security.yml)
[![CodeQL](https://github.com/seadmustafa/polyglot-bank/actions/workflows/codeql.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/codeql.yml)
[![Images](https://github.com/seadmustafa/polyglot-bank/actions/workflows/images.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/images.yml)
[![Docs](https://github.com/seadmustafa/polyglot-bank/actions/workflows/docs.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/docs.yml)
[![Performance](https://github.com/seadmustafa/polyglot-bank/actions/workflows/performance.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/performance.yml)
[![DAST](https://github.com/seadmustafa/polyglot-bank/actions/workflows/dast.yml/badge.svg?branch=main)](https://github.com/seadmustafa/polyglot-bank/actions/workflows/dast.yml)
<br>
[![Quality gate](https://sonarcloud.io/api/project_badges/measure?project=seadmustafa_polyglot-bank&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=seadmustafa_polyglot-bank)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=seadmustafa_polyglot-bank&metric=coverage)](https://sonarcloud.io/summary/new_code?id=seadmustafa_polyglot-bank)
[![Security rating](https://sonarcloud.io/api/project_badges/measure?project=seadmustafa_polyglot-bank&metric=security_rating)](https://sonarcloud.io/summary/new_code?id=seadmustafa_polyglot-bank)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue)](LICENSE)

> [!NOTE]
> **Status:** All six phases are done. You can sign in, verify your identity, open accounts, add
> demo money and send transfers through the saga, with fraud scoring by rules and an ONNX model,
> analyst review, crash recovery, notifications by e-mail and in the app, and account history and
> monthly statements from a separate read side. Every transfer is one trace across six services,
> four SLOs are checked under load on every pull request, OWASP ZAP attacks the stack as a signed-in
> customer, and a Helm chart runs the bank on Kubernetes. Every service has its own documented page,
> notifications are pushed over server-sent events, customer PII is encrypted with Vault, Kafka and
> service-to-service traffic are encrypted and authenticated, and property-based, mutation and
> consumer-driven contract tests guard the code.

## Contents

- [Why this project exists](#why-this-project-exists)
- [At a glance](#at-a-glance)
- [Architecture](#architecture)
- [Why each language](#why-each-language)
- [Design patterns map](#design-patterns-map)
- [Key flows](#key-flows)
- [Security posture](#security-posture)
- [Quality engineering](#quality-engineering)
- [Quick start](#quick-start)
- [Repository layout](#repository-layout)
- [Known limitations](#known-limitations)
- [Roadmap](#roadmap)
- [Architecture decisions](#architecture-decisions)
- [Tech stack](#tech-stack)
- [Contributing, security and license](#contributing-security-and-license)

## Why this project exists

Most microservice samples stop at "hello world in Docker". Real systems fail in the gaps between
services: a transfer half done, an event published twice, a token leaked to the browser. This
repository builds a small bank end to end so those gaps can be shown, tested and discussed.

### Goals

- Show distributed-system patterns (saga, outbox, inbox, CQRS, idempotency) in plain, readable code.
- Pick each language for a reason that a test or benchmark can check, not for variety.
- Treat security and quality as part of the build: every pull request runs the tests of every
  language, end-to-end and chaos journeys, SonarQube Cloud and the security scanners.
- Keep it runnable on a laptop with one command.

### Non-goals

- Not a production bank: KYC uses a stub verifier, the fraud model is trained on synthetic data
  and there is no real money movement.
- Not a platform: the [Helm chart](deploy/helm/polyglot-bank) deploys the application tier only.
  Postgres, Kafka, Valkey, Keycloak and telemetry come from their own operators or managed services
  ([ADR 0015](docs/adr/0015-helm-for-the-application-tier.md)).
- No workflow engine: the saga is hand-built on purpose ([ADR 0003](docs/adr/0003-hand-built-saga-orchestrator.md)).

<p align="right"><a href="#top">Back to top</a></p>

## At a glance

- **Tokens never reach the browser.** The Go gateway runs the OIDC code flow with PKCE and keeps
  tokens AES-256-GCM encrypted in Valkey
  ([`session.go`](services/edge-gateway/internal/session/session.go),
  [`auth.go`](services/edge-gateway/internal/auth/auth.go)).
- **Hexagonal services, checked by tests.** Domain code has no framework imports, and use cases
  reach the database and other services only through ports: no SQL, adapter classes or gRPC types
  in the application layer. ArchUnit fails the build if either changes
  ([ledger](services/ledger-service/src/test/java/io/github/seadmustafa/polyglotbank/ledger/ArchitectureTest.java), [payment](services/payment-service/src/test/java/io/github/seadmustafa/polyglotbank/payment/ArchitectureTest.java)).
- **A transfer saga that survives crashes.** Each step is saved before the next call; a recovery job
  resumes transfers that stopped moving, and ledger holds are idempotent per transfer
  ([`TransferOrchestrator`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/application/TransferOrchestrator.java),
  [`TransferRecovery`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/application/TransferRecovery.java)).
- **Outbox to Kafka, consumed exactly once.** Every service writes events in the same transaction as
  the state change, Debezium relays them, and the notification service applies each one once
  through an inbox, with retry and dead-letter topics
  ([`register-outbox-connectors.sh`](platform/kafka/register-outbox-connectors.sh),
  [`broker.go`](services/notification-service/internal/broker/broker.go)).
- **CQRS read side, reconciled.** insights-service projects `ledger.events` into its own database
  for history and statements, and CI fails if any account's balance or holds differ from the
  ledger ([`projection.py`](services/insights-service/src/insights_service/projection.py),
  [`reconcile.sh`](scripts/reconcile.sh)).
- **A fraud model trained in Python, run in Rust.** A seeded, gated logistic regression is
  exported to ONNX and compiled into the Rust scorer, which checks the model's sha256 at start-up;
  golden vectors prove both sides compute the same thing ([`ml/fraud-model`](ml/fraud-model), [`model.rs`](services/fraud-service/src/model.rs)).
- **Chaos-tested.** CI stops the ledger in the middle of a transfer and stops Kafka during one, and
  checks that every transfer finishes once and every event arrives
  ([`chaos.spec.ts`](tests/e2e/tests/chaos.spec.ts)); every night it does so under load.
- **SLOs checked under load.** Four objectives, generated burn-rate alerts with unit tests, and a
  k6 run on every pull request that fails if an SLO is missed or a transfer leaves no complete
  trace across the six services ([docs/slos.md](docs/slos.md), [`tests/perf`](tests/perf)).
- **Contracts first.** OpenAPI 3.1, Protobuf and 17 Avro schemas are linted in CI, and the web app's
  typed client is regenerated and diffed against the spec
  ([`contracts/`](contracts)).
- **Safe retries.** Opening an account takes an `Idempotency-Key`; a replay returns the first answer
  ([`JdbcIdempotencyStore`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/persistence/JdbcIdempotencyStore.java)).
- **Supply chain.** Every image is scanned, gets an SBOM and is signed with cosign on `main`
  ([`images.yml`](.github/workflows/images.yml)); every action is pinned by commit SHA. Operating
  system security fixes are reapplied at least daily, so a cached build layer cannot hold back a
  published fix.

<p align="right"><a href="#top">Back to top</a></p>

## Architecture

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/architecture-dark.svg">
  <img src="docs/diagrams/architecture-light.svg" width="880" alt="Architecture. The browser loads the React web app from nginx, which proxies /auth and /v1 to the Go edge gateway. The gateway signs users in with Keycloak, keeps encrypted sessions in Valkey and calls the Kotlin customer service, the Java ledger service and the Java payment service over REST with the user's token; the ledger asks the customer service for KYC status. The payment service scores each transfer with the Rust fraud service over gRPC and places and settles holds in the ledger under its own service identity. Each service has its own PostgreSQL database and an outbox that Debezium relays to Kafka. The Go notification service consumes customer and payment events and sends e-mails and in-app notifications. The Python insights service consumes ledger events into its own read database and serves history and statements through the gateway.">
</picture>
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/legend-dark.svg">
  <img src="docs/diagrams/legend-light.svg" width="880" alt="Legend: colours by language (Go, Rust, Java, Kotlin, Python, TypeScript); solid arrows are synchronous REST or gRPC calls; dashed arrows are asynchronous Kafka messages; dashed cards are planned.">
</picture>

| Service | Language | Port | Status | Owns |
| --- | --- | --- | --- | --- |
| [web-app](apps/web-app) | TypeScript, React 19, nginx | 5173 | Done | UI; proxies `/auth` and `/v1` to the gateway |
| [edge-gateway](services/edge-gateway) | Go | 8080 | Done | Sign-in, sessions, CSRF, rate limits, routing |
| [customer-service](services/customer-service) | Kotlin, Spring Boot | 8081 | Done | Profile and KYC (`customer_db`) |
| [ledger-service](services/ledger-service) | Java, Spring Boot | 8083 | Done | Accounts, IBANs, double-entry journal and holds (`ledger_db`) |
| [payment-service](services/payment-service) | Java, Spring Boot | 8082 | Done | Transfer saga, recovery, analyst reviews (`payment_db`) |
| [fraud-service](services/fraud-service) | Rust, axum, tonic, tract | 8084, gRPC 9090 | Done | Transfer scoring over gRPC: rules plus the ONNX model from [`ml/fraud-model`](ml/fraud-model) |
| [notification-service](services/notification-service) | Go | 8086 | Done | Notifications from Kafka events: inbox, e-mail, in-app feed (`notification_db`) |
| [insights-service](services/insights-service) | Python, FastAPI | 8085 | Done | Read side: history and statements projected from `ledger.events` (`insights_db`) |

More detail: [a page per service](docs/services/README.md) (C4 context and container diagrams, data
model, interfaces, flows and failure behaviour), [user journeys](docs/journeys.md) for the three
personas, [architecture](docs/architecture.md) (communication, events, identities, failure
handling), [operations guide](docs/operations.md) (running, health, dead letters, stuck transfers)
and [testing](docs/testing.md).

<p align="right"><a href="#top">Back to top</a></p>

## Why each language

One language per workload, each chosen for a property we intend to measure
([ADR 0002](docs/adr/0002-one-language-per-workload.md)).

| Service | Language | Why | Evidence |
| --- | --- | --- | --- |
| edge-gateway | Go | Many concurrent connections at low memory; a static binary that starts fast | [`proxy.go`](services/edge-gateway/internal/proxy/proxy.go); 10,000-session load test in [`sessions.js`](tests/perf/sessions.js), nightly |
| customer-service | Kotlin | Null safety and concise domain types for KYC rules | [`KycStatus.kt`](services/customer-service/src/main/kotlin/io/github/seadmustafa/polyglotbank/customer/domain/KycStatus.kt), [`KycStatusTest`](services/customer-service/src/test/kotlin/io/github/seadmustafa/polyglotbank/customer/domain/KycStatusTest.kt) |
| ledger-service | Java | Mature transactions, row locks and exact `BigDecimal` money | [`Money.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/domain/Money.java), [`Iban.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/domain/Iban.java), [`ReservationService.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/application/ReservationService.java) (row locks; concurrent holds never overdraw) |
| payment-service | Java | Saga state and its outbox row commit in one local transaction | [`TransferService.java`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/application/TransferService.java) |
| fraud-service | Rust | On every transfer, so tail latency matters: no GC pauses, memory safety | [`fraud.proto`](contracts/proto/polyglotbank/fraud/v1/fraud.proto), [`lib.rs`](services/fraud-service/src/lib.rs); p99.9 under 25 ms at 1,000 scores a second ([`fraud.js`](tests/perf/fraud.js), [`scoring.rs`](services/fraud-service/benches/scoring.rs)) |
| notification-service | Go | Concurrent consumers, dispatcher and API in one small static binary | [`broker.go`](services/notification-service/internal/broker/broker.go), [`mailer.go`](services/notification-service/internal/mailer/mailer.go), push over SSE in [`push`](services/notification-service/internal/push) |
| insights-service | Python | Aggregation, reporting and ML tooling live in this ecosystem | [`read_model.py`](services/insights-service/src/insights_service/read_model.py) (running balances and statements in SQL); model training in [`ml/fraud-model`](ml/fraud-model) |
| web-app | TypeScript | A client generated from OpenAPI catches contract drift at compile time | [`schema.d.ts`](apps/web-app/src/api/schema.d.ts) and the drift check in [`ci.yml`](.github/workflows/ci.yml) |

<p align="right"><a href="#top">Back to top</a></p>

## Design patterns map

| Pattern | Where | Problem it solves | Status |
| --- | --- | --- | --- |
| Backend for frontend / token handler | [`auth.go`](services/edge-gateway/internal/auth/auth.go), [`proxy.go`](services/edge-gateway/internal/proxy/proxy.go) | Keeps OAuth tokens out of JavaScript; one place for CSRF and rate limits | Done |
| Encrypted server-side session | [`session.go`](services/edge-gateway/internal/session/session.go) | A dump of Valkey yields no usable session ids or tokens ([ADR 0008](docs/adr/0008-sessions-encrypted-in-valkey.md)) | Done |
| Hexagonal (ports and adapters) | [customer `Ports.kt`](services/customer-service/src/main/kotlin/io/github/seadmustafa/polyglotbank/customer/domain/Ports.kt), [ledger `domain/`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/domain) | Business rules testable without Spring or a database; use cases see ports only, such as payment's [`TransferRepository`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/domain/TransferRepository.java), [`Ledger`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/domain/Ledger.java) and [`FraudScorer`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/domain/FraudScorer.java) | Done, enforced by ArchUnit |
| Transactional outbox | [`JdbcCustomerEventOutbox.kt`](services/customer-service/src/main/kotlin/io/github/seadmustafa/polyglotbank/customer/adapter/persistence/JdbcCustomerEventOutbox.kt), [`JdbcAccountOutbox.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/persistence/JdbcAccountOutbox.java) | No dual write between database and Kafka ([ADR 0004](docs/adr/0004-outbox-relay-with-debezium.md)) | Done: Debezium relays customer, ledger and payment outboxes |
| Idempotent API | [`JdbcIdempotencyStore.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/persistence/JdbcIdempotencyStore.java) | Client retries never open two accounts; a different body under the same key is rejected | Done |
| Optimistic locking | [`JdbcCustomerRepository.kt`](services/customer-service/src/main/kotlin/io/github/seadmustafa/polyglotbank/customer/adapter/persistence/JdbcCustomerRepository.kt) | Concurrent KYC updates cannot overwrite each other | Done |
| Token relay between services | [`HttpCustomerDirectory.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/customer/HttpCustomerDirectory.java) | Ledger checks KYC as the user, no shared service account ([ADR 0007](docs/adr/0007-kyc-check-by-token-relay.md)) | Done |
| Database per service | [`init-databases.sh`](platform/postgres/init-databases.sh) | Services change their schema independently; least-privilege roles | Done |
| Orchestrated saga with compensation | [`TransferOrchestrator.java`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/application/TransferOrchestrator.java) | A transfer across fraud, ledger and payment without a distributed transaction ([ADR 0003](docs/adr/0003-hand-built-saga-orchestrator.md), [ADR 0009](docs/adr/0009-synchronous-ledger-commands-and-saga-recovery.md)) | Done |
| Saga recovery | [`TransferRecovery.java`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/application/TransferRecovery.java) | A crash or outage never leaves a transfer, or a hold, stuck | Done |
| Service identity (client credentials) | [`ServiceTokenProvider.java`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/adapter/security/ServiceTokenProvider.java), [ledger `SecurityConfig`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/security/SecurityConfig.java) | Only payment-service can move money; a customer token cannot skip the fraud check | Done |
| Double-entry journal and holds | [`ReservationService.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/application/ReservationService.java) | Every posting balances; available balance = booked − active holds | Done |
| Inbox (idempotent consumer) | [`postgres.go`](services/notification-service/internal/store/postgres.go) | Redelivered or replayed Kafka messages are applied once ([ADR 0010](docs/adr/0010-notifications-from-events.md)) | Done |
| Retry and dead-letter topics, DLQ replay | [`broker.go`](services/notification-service/internal/broker/broker.go), [`create-topics.sh`](platform/kafka/create-topics.sh) | A failing or malformed event never blocks a partition and is never lost | Done |
| Database as delivery queue | [`mailer.go`](services/notification-service/internal/mailer/mailer.go) | E-mails survive crashes; back-off and a final FAILED state | Done |
| Fallback on dependency failure | [ADR 0005](docs/adr/0005-fraud-scorer-fallback.md) | Transfers keep flowing when the fraud scorer is down | Done |
| CQRS read side | [`projection.py`](services/insights-service/src/insights_service/projection.py), [`read_model.py`](services/insights-service/src/insights_service/read_model.py) | History and statements without loading the ledger ([ADR 0011](docs/adr/0011-read-side-from-ledger-events.md)) | Done |
| Reconciliation | [`reconcile.sh`](scripts/reconcile.sh) | Proves the read side agrees with the ledger, account by account | Done, a CI gate |
| Keyset (cursor) pagination | [`read_model.py`](services/insights-service/src/insights_service/read_model.py) | Stable pages while new entries arrive | Done |
| Model hand-over through ONNX, with a quality gate | [`train.py`](ml/fraud-model/src/fraud_model/train.py), [`model.rs`](services/fraud-service/src/model.rs) | Train in Python, serve in Rust, ship only a model that passed its gate ([ADR 0012](docs/adr/0012-fraud-model-onnx-hand-over.md)) | Done |
| Trace context through the outbox | [`TraceContextCarrier.java`](services/payment-service/src/main/java/io/github/seadmustafa/polyglotbank/payment/observability/TraceContextCarrier.java), [`register-outbox-connectors.sh`](platform/kafka/register-outbox-connectors.sh) | One trace from the browser's request to the e-mail and the statement line, across Kafka ([ADR 0013](docs/adr/0013-one-trace-per-transfer.md)) | Done |
| Multi-window, multi-burn-rate SLO alerts | [`generate-slo-rules.py`](scripts/generate-slo-rules.py), [`slo.rules.yaml`](platform/observability/rules/slo.rules.yaml) | Page when the error budget burns fast, open a ticket when it burns slowly, stay quiet otherwise ([ADR 0014](docs/adr/0014-slos-and-the-performance-gate.md)) | Done, alert rules unit-tested |
| Default-deny network policies from the call graph | [`networkpolicy.yaml`](deploy/helm/polyglot-bank/templates/networkpolicy.yaml) | Each pod talks only to what it calls; only payment-service reaches the fraud scorer ([ADR 0015](docs/adr/0015-helm-for-the-application-tier.md)) | Done |

<p align="right"><a href="#top">Back to top</a></p>

## Key flows

### Sign-in and request flow (Done, Phase 2)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/signin-flow-dark.svg">
  <img src="docs/diagrams/signin-flow-light.svg" width="880" alt="Sequence diagram. Sign in: the browser calls /auth/login through nginx; the gateway redirects to Keycloak with state, nonce and a PKCE challenge and sets a login cookie; after sign-in Keycloak redirects back to /auth/callback; the gateway exchanges the code with the PKCE verifier, checks state, nonce, issuer, audience and authorised party, stores the tokens encrypted in Valkey and sets an HttpOnly, Secure, SameSite Strict session cookie. API call: the browser posts to /v1/accounts with a CSRF header and an Idempotency-Key; the gateway loads and refreshes the session and forwards the access token as a Bearer header with cookies stripped; the ledger checks KYC with the customer service using the same token and returns 201.">
</picture>

### Transfer saga (Done, Phase 3)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/transfer-saga-dark.svg">
  <img src="docs/diagrams/transfer-saga-light.svg" width="880" alt="State machine. INITIATED, then SCREENING with a gRPC call to the Rust fraud service; approve moves to RESERVING, review to HELD_FOR_REVIEW, decline to REJECTED. An analyst approves a held transfer (to RESERVING) or rejects it. RESERVING places a hold in the ledger; a placed hold moves to SETTLING, a rejection to FAILED. SETTLING commits the hold and moves to COMPLETED; a rejected commit moves to FAILED with the hold released. Ledger commands are REST calls under payment-service's own identity, idempotent per transfer. A recovery job claims transfers idle for more than 30 seconds and resumes them.">
</picture>

### Event flow (Done, Phases 3 and 4)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/event-flow-dark.svg">
  <img src="docs/diagrams/event-flow-light.svg" width="880" alt="Producers write to outbox tables: customer-service (registration and KYC decisions), ledger-service (accounts, deposits, holds) and payment-service (transfer states). Debezium relays outbox rows to the Kafka topics customer.events, ledger.events and payment.events; topics ledger.commands and fraud.decisions also exist. notification-service consumes customer and payment events through an inbox; a failed event moves to the retry topic and, after four attempts, to the dead-letter topic, from which it can be replayed. insights-service consumes ledger events through its own inbox, retry and dead-letter topics into the read database behind history and statements.">
</picture>

<p align="right"><a href="#top">Back to top</a></p>

## Security posture

What is in place today, each item linked to where it lives:

- **Sessions:** `__Host-` cookies, `HttpOnly`, `Secure`, `SameSite=Strict`; session data encrypted
  with AES-256-GCM, keys stored as HMACs ([`session.go`](services/edge-gateway/internal/session/session.go)).
  Parallel calls near token expiry share one refresh per session, so Keycloak's refresh-token
  rotation never signs a customer out ([ADR 0008](docs/adr/0008-sessions-encrypted-in-valkey.md)).
- **OIDC hardening:** PKCE, `state` bound to a login cookie, `nonce`, issuer, audience and
  authorised-party checks ([`client.go`](services/edge-gateway/internal/oidc/client.go)).
- **CSRF:** state-changing API calls need the `X-CSRF-Token` header from the session
  ([`auth.go`](services/edge-gateway/internal/auth/auth.go)).
- **Rate limits** per IP on `/auth` and per user on `/v1`
  ([`ratelimit.go`](services/edge-gateway/internal/ratelimit/ratelimit.go)). Behind an ingress,
  the web app's nginx trusts `X-Forwarded-For` only from the cluster's own ranges, so one client
  cannot lock everyone out of sign-in (PT-07).
- **Resource servers:** customer, ledger and payment validate the JWT and the `customer` role; reads
  are scoped to the owner ([ledger `SecurityConfig`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/security/SecurityConfig.java)).
- **Money moves only through the saga:** ledger hold commands require payment-service's own
  client-credentials token (role `ledger-commands`); analysts (`analyst`) decide held transfers,
  and each decision is stored with the analyst id
  ([ADR 0009](docs/adr/0009-synchronous-ledger-commands-and-saga-recovery.md)).
- **No personal data in events:** events carry ids and codes; notification-service looks up an
  e-mail address only when it sends, under its own identity (`pb-notification`, role
  `customer-contact`) ([ADR 0010](docs/adr/0010-notifications-from-events.md)). E-mail header
  values are stripped of line breaks.
- **Demo money is local only:** deposits are off unless `DEMO_FUNDING_ENABLED=true` (set by
  Compose) and capped per request.
- **Errors:** RFC 9457 problem details without stack traces or messages.
- **Model integrity:** fraud-service refuses to start if the embedded model's sha256 differs from
  its metadata, and the training tool writes only to fraud-service's model directory: it takes no
  path from the command line ([`model.rs`](services/fraud-service/src/model.rs),
  [`cli.py`](ml/fraud-model/src/fraud_model/cli.py)).
- **Read side SQL:** one fixed, parameterised query per endpoint; no SQL is assembled from input
  ([`read_model.py`](services/insights-service/src/insights_service/read_model.py)).
- **Containers:** read-only root file systems, all capabilities dropped, `no-new-privileges`, ports
  bound to `127.0.0.1` ([`compose.yaml`](platform/compose/compose.yaml)). On Kubernetes the chart
  meets the restricted Pod Security Standard, mounts no service account token and puts every pod
  behind default-deny network policies ([`deploy/helm`](deploy/helm/polyglot-bank)).
- **Trace context from the internet is not trusted:** the gateway starts its own trace, keeps the
  caller's only as a link, drops the caller's `baggage` before its own span can read it, and
  strips `traceparent`, `tracestate` and `baggage` before proxying
  ([ADR 0013](docs/adr/0013-one-trace-per-transfer.md)). Access logs drop line breaks from
  client-supplied values, and every service's logs carry the trace and span ids.
- **DAST:** OWASP ZAP scans the running stack as a signed-in customer on every pull request and
  fails on any High alert or a regression in a control the bank relies on
  ([docs/security/dast.md](docs/security/dast.md)). Security journeys pin IDOR, CSRF, cookie,
  header and logout behaviour ([`security.spec.ts`](tests/e2e/tests/security.spec.ts)). Findings
  and their status are in the [penetration test self-assessment](docs/security/pentest-self-assessment.md),
  an internal review and not an independent test.
- **Secrets:** generated into a git-ignored `.env` by [`generate-env.sh`](scripts/generate-env.sh);
  gitleaks scans the full history on every push.
- **PII at rest:** customer e-mail and name are stored as Vault Transit ciphertexts; the key never
  leaves Vault and customer-service may only encrypt and decrypt with it
  ([ADR 0018](docs/adr/0018-pii-encryption-with-vault-transit.md)).
- **Kafka:** every listener is SASL_SSL; each client signs in as its own user and ACLs give it only
  its own topics and groups ([ADR 0019](docs/adr/0019-kafka-sasl-ssl-and-acls.md)).
- **Scanners:** CodeQL, Semgrep, Trivy, Checkov, hadolint, dependency review, gosec, govulncheck,
  cargo-deny, bandit, pip-audit, `pnpm audit` ([`security.yml`](.github/workflows/security.yml)).

- **Between services (Kubernetes):** mutual TLS from a Linkerd mesh; every pod accepts only clients
  with a mesh identity, and NetworkPolicy still decides who may call whom
  ([ADR 0020](docs/adr/0020-service-mtls-with-a-mesh.md)). Docker Compose stays plaintext between
  services on its private network.

Report vulnerabilities as described in [SECURITY.md](SECURITY.md).

<p align="right"><a href="#top">Back to top</a></p>

## Quality engineering

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/testing-pyramid-dark.svg">
  <img src="docs/diagrams/testing-pyramid-light.svg" width="880" alt="Testing pyramid, bottom to top: unit tests in all six languages; ArchUnit architecture tests; Testcontainers PostgreSQL integration tests for accounts, holds under concurrency, the saga and its recovery; contract checks for OpenAPI, Protobuf, Avro and the generated TypeScript client; Playwright end-to-end and chaos journeys (ledger and Kafka outages) and security journeys; k6 load tests judged by the SLOs, nightly chaos under load, and OWASP ZAP as a signed-in customer. Property-based tests in every language, consumer-driven event contracts and mutation testing complete it.">
</picture>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/devsecops-pipeline-dark.svg">
  <img src="docs/diagrams/devsecops-pipeline-light.svg" width="880" alt="DevSecOps pipeline. ci.yml builds and tests Go (three modules), Rust, Python, TypeScript and the Java and Kotlin services with linters and vulnerability checks, then lints contracts, boots the platform with Docker Compose, runs Playwright and chaos journeys and checks the SonarQube Cloud quality gate; it also lints the Helm chart, validates it against the Kubernetes schemas and has a kind API server admit it. performance.yml runs k6 against the SLOs, and dast.yml runs OWASP ZAP. security.yml and codeql.yml run gitleaks, Semgrep, Trivy, Checkov, hadolint, dependency review and CodeQL. images.yml on main builds eight images, gates on Trivy, writes a CycloneDX SBOM, pushes to GHCR and signs with cosign.">
</picture>

**Gates that fail a pull request:**

- any test, linter or type check, in every language, or coverage under 80% in the Python and
  web projects;
- contract lint, or a generated client that is out of date;
- the Compose platform not healthy, an outbox connector not running or no events reaching Kafka;
- a Playwright or chaos journey, the read side not matching the ledger, or any event in a
  dead-letter topic (read from each topic's end offsets; the check fails if it cannot read them,
  [`check-dead-letters.sh`](scripts/check-dead-letters.sh));
- a fraud model below its quality gate, or golden vectors that disagree between Python and Rust;
- an SLO not met under the k6 load, or a transfer under load without a complete trace
  ([`performance.yml`](.github/workflows/performance.yml), [docs/slos.md](docs/slos.md));
- an SLO rule file out of step with its generator, or an alert rule unit test failing;
- a High ZAP alert, or a regression in a security control ZAP checks ([`dast.yml`](.github/workflows/dast.yml));
- a Helm chart that fails lint, schema validation, Checkov or the restricted Pod Security Standard;
- the SonarQube Cloud quality gate;
- fixable high or critical vulnerabilities in dependencies or images (Trivy), or a secret in the
  history (gitleaks);
- a stale diagram, a broken link or a Markdown lint error ([`docs.yml`](.github/workflows/docs.yml)).

**Built to stay green.** Shared CI runners hit public registry limits, so CI pulls Docker Hub images
through Google's mirror ([`docker-hub-mirror`](.github/actions/docker-hub-mirror/action.yml)),
retries image pulls with back-off, and downloads Trivy's databases from three registries in turn.
A red build should mean a real problem.

**Found while hardening.** Phase 5 fixed what its own tests and scans turned up: the gateway sent
its security headers twice when a service also set them; the availability SLO read a run with no
errors at all as "no traffic"; ZAP's contract import called sign-out and ended its own session
before the active scan; the dead-letter gate could pass when Kafka was down; and a full load run was
judged over too short a window. Each fix has a test or a check that fails without it, and the list
is in [pull request #27](https://github.com/seadmustafa/polyglot-bank/pull/27).

**Nightly:** the full load profile (25 transfers and 75 reads a second for 15 minutes, 10,000
sessions, 1,000 fraud scores a second) and the chaos journeys under load, followed by
reconciliation. **Also:** property-based and fuzz tests in every language, consumer-driven contract
tests (each consumer's needs checked against the events the journeys really publish), and mutation
testing of the fraud scoring and the web app. The full list is in [docs/testing.md](docs/testing.md).

<p align="right"><a href="#top">Back to top</a></p>

## Quick start

**Prerequisites:** Docker with Compose v2, GNU make, bash and openssl. For the end-to-end tests
also Node.js 24 and pnpm 10; for model training, [uv](https://docs.astral.sh/uv/).

```bash
git clone https://github.com/seadmustafa/polyglot-bank.git && cd polyglot-bank
make env      # writes .env with random secrets (git-ignored); re-run after pulling to add new ones
make up-all   # build and start everything, then create topics and the Vault key
```

| URL | What |
| --- | --- |
| <http://localhost:5173> | Web app |
| <http://localhost:8180> | Keycloak (realm `polyglot-bank`) |
| <http://localhost:3000> | Grafana (LGTM stack) |
| <http://localhost:8025> | Mailpit: every e-mail the bank sends |

**Try it:** open the web app, choose **Sign in** and use **Register** on the Keycloak page to create
a user. Then pick an identity document, choose **Verify my identity**, pick a currency and choose
**Open account** twice. Use **Add demo funds** on the first account, then send a transfer to the
second account's IBAN and watch it reach `COMPLETED`. A few seconds later the **Notifications** card
shows "Transfer sent", and the same message is in Mailpit; the **Activity** card lists the
deposit and the transfer with the balance after each, and this month's money in and out. The KYC step uses a
[stub verifier](services/customer-service/src/main/kotlin/io/github/seadmustafa/polyglotbank/customer/adapter/kyc/StubKycVerifier.kt)
that approves every upload except two reserved test ids, which send the case to review or reject it.

```bash
make e2e      # Playwright journeys against the running stack
make chaos    # stop the ledger and Kafka during transfers; nothing may be lost
make reconcile          # the read side must match the ledger, account by account
make perf     # k6 load, then check the SLOs and the traces (PROFILE=smoke|ci|full)
make dast     # OWASP ZAP as a signed-in customer (raise RATE_LIMIT_PER_MINUTE first)
make helm-check         # lint the Helm chart and validate its manifests
make train-fraud-model  # retrain the fraud model, gate it and write it to fraud-service
make test     # unit and integration tests for every language
make down     # stop, keep data   ·   make clean  # stop and delete data
```

Run `make help` for every target.

<p align="right"><a href="#top">Back to top</a></p>

## Repository layout

```text
apps/web-app/            React + TypeScript UI, served by nginx
services/
  edge-gateway/          Go: OIDC BFF, sessions, proxy
  customer-service/      Kotlin: profile and KYC
  ledger-service/        Java: accounts, IBANs, money
  payment-service/       Java: transfer saga, recovery, reviews
  fraud-service/         Rust: fraud scoring over gRPC
  insights-service/      Python: read side, history and statements (CQRS)
  notification-service/  Go: notifications, inbox, retry/DLQ, e-mail
libs/go-platform/        shared Go HTTP server and config helpers
ml/fraud-model/          Python: fraud model training, quality gate and ONNX export
contracts/               OpenAPI, Protobuf, Avro (+ generator)
platform/                Compose, Keycloak realm, Kafka topics, Postgres and Vault init, SLO rules and dashboards
deploy/helm/             Helm chart for the application tier on Kubernetes
tests/e2e/               Playwright journeys, chaos and security
tests/perf/              k6 load tests (fraud gRPC, transfers, 10,000 sessions)
scripts/                 secrets, reconciliation, SLO and trace checks, DAST, Helm checks
.github/                 CI, security, image and docs workflows; shared actions
docs/                    service pages, journeys, architecture, operations, testing, ADRs, diagrams
```

**Reading guide.** Follow one request from the browser to the database:

1. [`apps/web-app/src/api/client.ts`](apps/web-app/src/api/client.ts): the typed client adds the CSRF header.
2. [`services/edge-gateway/internal/auth/auth.go`](services/edge-gateway/internal/auth/auth.go): login, callback and the session guard.
3. [`services/edge-gateway/internal/proxy/proxy.go`](services/edge-gateway/internal/proxy/proxy.go): routing and token relay.
4. [`AccountController.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/adapter/web/AccountController.java) → [`AccountService.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/application/AccountService.java) → [`Account.java`](services/ledger-service/src/main/java/io/github/seadmustafa/polyglotbank/ledger/domain/Account.java): adapter, application, domain.
5. [`V1__accounts.sql`](services/ledger-service/src/main/resources/db/migration/V1__accounts.sql): tables, outbox and idempotency keys.
6. [`onboarding.spec.ts`](tests/e2e/tests/onboarding.spec.ts): the same journey as a test.

<p align="right"><a href="#top">Back to top</a></p>

## Known limitations

Deliberate trade-offs today, each a candidate for a later phase:

- **Fraud history is per instance and in memory.** Velocity and usual-amount features reset when
  fraud-service restarts, and two instances would each see only their own traffic.
- **The fraud model is strict and trained on synthetic data.** Review is at 0.4 and decline at
  0.8; these thresholds need tuning against real outcomes before anyone relies on them.
- **A read-side rebuild is bounded by Kafka retention.** Replaying `ledger.events` from scratch
  works for 7 days of history; older history needs a snapshot or a backfill from the ledger.
- **Events from before Phase 4 carry no amounts.** The read side sends them to its dead-letter
  topic after its retries rather than guess; a one-off backfill would be needed for older data.
- **Statements use UTC months**, not the customer's time zone.
- **On Kubernetes, fraud history is per replica.** fraud-service runs a fixed two replicas, so each
  sees about half of a customer's transfers until history moves to a shared store.
- **Docker Compose traffic between services is plaintext.** In Kubernetes a Linkerd mesh gives
  mutual TLS (ADR 0020); locally the services share one machine's private network. Kafka is TLS
  with per-client users everywhere (ADR 0019).
- **Some contract and plan items are not built yet.** Account freeze and unfreeze are in the
  OpenAPI contract but have no implementation; step-up MFA for large transfers, resolving a manual
  KYC review and an analyst screen are not built (analysts use the review API). Each service page
  under [docs/services](docs/services/README.md) lists what its service does not do.
- **Load numbers come from a shared CI runner.** The nightly profile asks for 1,000 fraud
  scores a second. At 2,000 the runner itself became the limit: the slowest 0.1% of scores took
  between 26 and 167 ms depending on the night, against the 25 ms objective. Transfers
  are set to 25 a second for the same reason: at 50, most nightly runs missed their objectives.
  Treat the numbers as a trend, not a capacity figure for production hardware; measuring a higher
  rate reliably needs a dedicated runner.

<p align="right"><a href="#top">Back to top</a></p>

## Roadmap

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/diagrams/roadmap-dark.svg">
  <img src="docs/diagrams/roadmap-light.svg" width="880" alt="Roadmap of six phases, all done: 1 Foundations, 2 Walking skeleton, 3 Transfer saga, 4 Read side and ML, 5 Hardening and 6 Documentation with push notifications, PII encryption, mTLS, Kafka TLS and the advanced tests.">
</picture>

| Phase | Delivers | Exit gate | Status |
| --- | --- | --- | --- |
| 1. Foundations | Monorepo, contracts, local platform, CI with SonarQube and security scans, a runnable service in every language | Every service starts; CI green | Done ([#1](https://github.com/seadmustafa/polyglot-bank/pull/1)) |
| 2. Walking skeleton | OIDC BFF gateway, KYC, open an account, web app, Playwright E2E | Sign-in → KYC → account passes in CI | Done ([#9](https://github.com/seadmustafa/polyglot-bank/pull/9)) |
| 3. Transfer saga | Double-entry journal and holds, payment saga with compensation, Rust fraud scoring over gRPC with fallback, analyst review, saga recovery, service identities, outbox relay, notification service with inbox, retry and DLQ, concurrency and chaos tests | No lost or duplicated money under failure | Done ([#14](https://github.com/seadmustafa/polyglot-bank/pull/14)) |
| 4. Read side and ML | Insights projections, history and statements, fraud-model training and ONNX hand-over | Projections match ledger totals | Done ([#15](https://github.com/seadmustafa/polyglot-bank/pull/15)) |
| 5. Hardening | k6 performance suite, scheduled chaos, tracing in every service, DAST and pentest self-assessment, Helm on Kubernetes, SLO dashboards and burn-rate alerts | SLOs met under load | Done ([#27](https://github.com/seadmustafa/polyglot-bank/pull/27)) |
| 6. Documentation | C4, ER and sequence diagrams, user journeys for every service; moved from Phase 5: push notifications (SSE), PII encryption with Vault Transit, mTLS and Kafka SASL/TLS, property-based, mutation and consumer-driven contract tests | Every service documented | Done ([#31](https://github.com/seadmustafa/polyglot-bank/pull/31), [#32](https://github.com/seadmustafa/polyglot-bank/pull/32), [#33](https://github.com/seadmustafa/polyglot-bank/pull/33), [#34](https://github.com/seadmustafa/polyglot-bank/pull/34), [#35](https://github.com/seadmustafa/polyglot-bank/pull/35), [#47](https://github.com/seadmustafa/polyglot-bank/pull/47), this PR) |

No dates are promised.

<p align="right"><a href="#top">Back to top</a></p>

## Architecture decisions

| ADR | Decision |
| --- | --- |
| [0001](docs/adr/0001-record-architecture-decisions.md) | Record architecture decisions |
| [0002](docs/adr/0002-one-language-per-workload.md) | One language per workload |
| [0003](docs/adr/0003-hand-built-saga-orchestrator.md) | Hand-built saga orchestrator |
| [0004](docs/adr/0004-outbox-relay-with-debezium.md) | Relay the outbox with Debezium CDC |
| [0005](docs/adr/0005-fraud-scorer-fallback.md) | Fallback when the fraud scorer is unavailable |
| [0006](docs/adr/0006-gateway-as-token-handler.md) | Gateway as token handler |
| [0007](docs/adr/0007-kyc-check-by-token-relay.md) | KYC check by token relay |
| [0008](docs/adr/0008-sessions-encrypted-in-valkey.md) | Sessions encrypted in Valkey |
| [0009](docs/adr/0009-synchronous-ledger-commands-and-saga-recovery.md) | Synchronous ledger commands, a service identity and saga recovery |
| [0010](docs/adr/0010-notifications-from-events.md) | Notifications from events, with an inbox, retry topics and a dead-letter topic |
| [0011](docs/adr/0011-read-side-from-ledger-events.md) | The read side follows the ledger's events |
| [0012](docs/adr/0012-fraud-model-onnx-hand-over.md) | A fraud model trained in Python and run in Rust through ONNX |
| [0013](docs/adr/0013-one-trace-per-transfer.md) | One trace per transfer, across HTTP, gRPC and Kafka |
| [0014](docs/adr/0014-slos-and-the-performance-gate.md) | SLOs with burn-rate alerts, and a performance gate that checks them under load |
| [0015](docs/adr/0015-helm-for-the-application-tier.md) | One Helm chart for the application tier, with stateful services outside it |
| [0016](docs/adr/0016-dast-and-security-regression-tests.md) | DAST as an authenticated customer, and security findings pinned by tests |
| [0017](docs/adr/0017-push-notifications-over-sse.md) | Push notifications over server-sent events, fanned out with PostgreSQL LISTEN/NOTIFY |
| [0018](docs/adr/0018-pii-encryption-with-vault-transit.md) | Customer PII encrypted with Vault Transit |
| [0019](docs/adr/0019-kafka-sasl-ssl-and-acls.md) | Kafka over TLS with a user and ACLs per client |
| [0020](docs/adr/0020-service-mtls-with-a-mesh.md) | Mutual TLS between services from a service mesh |

<p align="right"><a href="#top">Back to top</a></p>

## Tech stack

Only technology used in the repository today. Planned additions are listed in the
[roadmap](#roadmap).

**Languages**
![Go 1.26](https://img.shields.io/badge/Go_1.26-00ADD8?style=flat-square&logo=go&logoColor=white)
![Rust 1.91](https://img.shields.io/badge/Rust_1.91-B7410E?style=flat-square&logo=rust&logoColor=white)
![Java 25](https://img.shields.io/badge/Java_25-E76F00?style=flat-square&logo=openjdk&logoColor=white)
![Kotlin 2.4](https://img.shields.io/badge/Kotlin_2.4-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Python 3.13](https://img.shields.io/badge/Python_3.13-3776AB?style=flat-square&logo=python&logoColor=white)
![TypeScript 6](https://img.shields.io/badge/TypeScript_6-3178C6?style=flat-square&logo=typescript&logoColor=white)
![SQL](https://img.shields.io/badge/SQL-336791?style=flat-square&logo=postgresql&logoColor=white)

**Frameworks and libraries**
![Spring Boot 4](https://img.shields.io/badge/Spring_Boot_4-6DB33F?style=flat-square&logo=springboot&logoColor=white)
![Spring Security](https://img.shields.io/badge/Spring_Security-6DB33F?style=flat-square&logo=springsecurity&logoColor=white)
![React 19](https://img.shields.io/badge/React_19-087EA4?style=flat-square&logo=react&logoColor=white)
![TanStack Query](https://img.shields.io/badge/TanStack_Query-FF4154?style=flat-square&logo=reactquery&logoColor=white)
![Vite](https://img.shields.io/badge/Vite-646CFF?style=flat-square&logo=vite&logoColor=white)
![FastAPI](https://img.shields.io/badge/FastAPI-009688?style=flat-square&logo=fastapi&logoColor=white)
![Pydantic](https://img.shields.io/badge/Pydantic-E92063?style=flat-square&logo=pydantic&logoColor=white)
![Uvicorn](https://img.shields.io/badge/Uvicorn-2C3E50?style=flat-square)
![axum](https://img.shields.io/badge/axum-B7410E?style=flat-square&logo=rust&logoColor=white)
![Tokio](https://img.shields.io/badge/Tokio-333333?style=flat-square)
![gRPC + tonic](https://img.shields.io/badge/gRPC_+_tonic-244C5A?style=flat-square)
![Protocol Buffers](https://img.shields.io/badge/Protocol_Buffers-4285F4?style=flat-square&logo=google&logoColor=white)
![franz-go](https://img.shields.io/badge/franz--go-00ADD8?style=flat-square&logo=go&logoColor=white)
![aiokafka](https://img.shields.io/badge/aiokafka-3776AB?style=flat-square&logo=python&logoColor=white)

**Data and messaging**
![PostgreSQL 18](https://img.shields.io/badge/PostgreSQL_18-4169E1?style=flat-square&logo=postgresql&logoColor=white)
![Valkey 9](https://img.shields.io/badge/Valkey_9-1E3A8A?style=flat-square)
![Apache Kafka 4](https://img.shields.io/badge/Apache_Kafka_4-231F20?style=flat-square&logo=apachekafka&logoColor=white)
![Avro + Schema Registry](https://img.shields.io/badge/Avro_+_Schema_Registry-1F2937?style=flat-square)
![Debezium](https://img.shields.io/badge/Debezium-6B7280?style=flat-square)
![Flyway](https://img.shields.io/badge/Flyway-CC0200?style=flat-square&logo=flyway&logoColor=white)
![Mailpit](https://img.shields.io/badge/Mailpit-2D3748?style=flat-square)

**Security**
![Keycloak](https://img.shields.io/badge/Keycloak-4D4D4D?style=flat-square&logo=keycloak&logoColor=white)
![OpenID Connect](https://img.shields.io/badge/OpenID_Connect-F78C40?style=flat-square&logo=openid&logoColor=white)
![Vault](https://img.shields.io/badge/Vault-FFEC6E?style=flat-square&logo=vault&logoColor=black)
![OWASP ZAP](https://img.shields.io/badge/OWASP_ZAP-00549E?style=flat-square&logo=owasp&logoColor=white)
![CodeQL](https://img.shields.io/badge/CodeQL-2F363D?style=flat-square&logo=github&logoColor=white)
![Semgrep](https://img.shields.io/badge/Semgrep-1B2A3A?style=flat-square)
![Trivy](https://img.shields.io/badge/Trivy-1904DA?style=flat-square&logo=trivy&logoColor=white)
![gitleaks](https://img.shields.io/badge/gitleaks-1F2937?style=flat-square)
![Checkov](https://img.shields.io/badge/Checkov-1F2937?style=flat-square)
![hadolint](https://img.shields.io/badge/hadolint-1F2937?style=flat-square)
![gosec + govulncheck](https://img.shields.io/badge/gosec_+_govulncheck-00ADD8?style=flat-square&logo=go&logoColor=white)
![cargo-deny](https://img.shields.io/badge/cargo--deny-B7410E?style=flat-square&logo=rust&logoColor=white)
![bandit + pip-audit](https://img.shields.io/badge/bandit_+_pip--audit-3776AB?style=flat-square&logo=python&logoColor=white)
![Dependabot](https://img.shields.io/badge/Dependabot-025E8C?style=flat-square&logo=dependabot&logoColor=white)

**Observability**
![OpenTelemetry](https://img.shields.io/badge/OpenTelemetry-425CC7?style=flat-square&logo=opentelemetry&logoColor=white)
![Grafana LGTM](https://img.shields.io/badge/Grafana_LGTM-F46800?style=flat-square&logo=grafana&logoColor=white)
![Prometheus rules + promtool](https://img.shields.io/badge/Prometheus_rules_+_promtool-E6522C?style=flat-square&logo=prometheus&logoColor=white)
![Micrometer](https://img.shields.io/badge/Micrometer-1A9CD7?style=flat-square)

**Machine learning**
![scikit-learn](https://img.shields.io/badge/scikit--learn-F7931E?style=flat-square&logo=scikitlearn&logoColor=white)
![NumPy](https://img.shields.io/badge/NumPy-013243?style=flat-square&logo=numpy&logoColor=white)
![ONNX](https://img.shields.io/badge/ONNX-005CED?style=flat-square&logo=onnx&logoColor=white)
![tract ONNX runtime](https://img.shields.io/badge/tract_ONNX_runtime-B7410E?style=flat-square&logo=rust&logoColor=white)

**Quality and testing**
![SonarQube Cloud](https://img.shields.io/badge/SonarQube_Cloud-126ED3?style=flat-square&logo=sonarqubecloud&logoColor=white)
![JUnit + ArchUnit](https://img.shields.io/badge/JUnit_+_ArchUnit-25A162?style=flat-square&logo=junit5&logoColor=white)
![JaCoCo](https://img.shields.io/badge/JaCoCo-C62828?style=flat-square)
![Testcontainers](https://img.shields.io/badge/Testcontainers-291A3F?style=flat-square)
![Playwright](https://img.shields.io/badge/Playwright-2EAD33?style=flat-square)
![Vitest](https://img.shields.io/badge/Vitest-6E9F18?style=flat-square&logo=vitest&logoColor=white)
![Testing Library](https://img.shields.io/badge/Testing_Library-E33332?style=flat-square&logo=testinglibrary&logoColor=white)
![pytest](https://img.shields.io/badge/pytest-0A9EDC?style=flat-square&logo=pytest&logoColor=white)
![k6](https://img.shields.io/badge/k6-7D64FF?style=flat-square&logo=k6&logoColor=white)
![Spectral + buf](https://img.shields.io/badge/Spectral_+_buf-1F2937?style=flat-square)
![golangci-lint](https://img.shields.io/badge/golangci--lint-00ADD8?style=flat-square&logo=go&logoColor=white)
![Clippy](https://img.shields.io/badge/Clippy-B7410E?style=flat-square&logo=rust&logoColor=white)
![Ruff](https://img.shields.io/badge/Ruff-D7FF64?style=flat-square&logo=ruff&logoColor=black)
![mypy](https://img.shields.io/badge/mypy-2A6DB2?style=flat-square&logo=python&logoColor=white)
![ESLint](https://img.shields.io/badge/ESLint-4B32C3?style=flat-square&logo=eslint&logoColor=white)
![markdownlint + lychee](https://img.shields.io/badge/markdownlint_+_lychee-1F2937?style=flat-square&logo=markdown&logoColor=white)

**Delivery**
![GitHub Actions](https://img.shields.io/badge/GitHub_Actions-2088FF?style=flat-square&logo=githubactions&logoColor=white)
![Docker Compose](https://img.shields.io/badge/Docker_Compose-2496ED?style=flat-square&logo=docker&logoColor=white)
![Helm](https://img.shields.io/badge/Helm-0F1689?style=flat-square&logo=helm&logoColor=white)
![Kubernetes](https://img.shields.io/badge/Kubernetes-326CE5?style=flat-square&logo=kubernetes&logoColor=white)
![kind + kubeconform](https://img.shields.io/badge/kind_+_kubeconform-326CE5?style=flat-square&logo=kubernetes&logoColor=white)
![nginx](https://img.shields.io/badge/nginx-009639?style=flat-square&logo=nginx&logoColor=white)
![Gradle](https://img.shields.io/badge/Gradle-02303A?style=flat-square&logo=gradle&logoColor=white)
![Cargo](https://img.shields.io/badge/Cargo-B7410E?style=flat-square&logo=rust&logoColor=white)
![uv](https://img.shields.io/badge/uv-DE5FE9?style=flat-square&logo=uv&logoColor=white)
![pnpm](https://img.shields.io/badge/pnpm-F69220?style=flat-square&logo=pnpm&logoColor=white)
![GHCR + cosign](https://img.shields.io/badge/GHCR_+_cosign-181717?style=flat-square&logo=github&logoColor=white)
![CycloneDX SBOM](https://img.shields.io/badge/CycloneDX_SBOM-1F2937?style=flat-square)

<p align="right"><a href="#top">Back to top</a></p>

## Contributing, security and license

- **Contributing:** see [CONTRIBUTING.md](CONTRIBUTING.md). Issues and pull requests are welcome.
- **Code of conduct:** everyone taking part follows [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
- **Security:** please report vulnerabilities privately, as described in [SECURITY.md](SECURITY.md).
- **Accessibility:** the web app's target, known gaps and how to report a barrier are in
  [ACCESSIBILITY.md](ACCESSIBILITY.md).
- **License:** [MIT](LICENSE).
- **Acknowledgements:** brand icons in the diagrams come from [Simple Icons](https://simpleicons.org)
  (CC0) and are vendored in [`docs/diagrams/icons`](docs/diagrams/icons). The diagrams are
  generated by [`docs/diagrams/src/diagrams.py`](docs/diagrams/src/diagrams.py); run it after
  changing them.

<p align="right"><a href="#top">Back to top</a></p>
