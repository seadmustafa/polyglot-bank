# Architecture

The full plan, including the feature list, design patterns, saga steps, data ownership, security
and test strategy, lives in the project's planning document. This page is the short version kept
next to the code.

## Services and ports

| Service | Language | Port | Owns |
| --- | --- | --- | --- |
| edge-gateway | Go | 8080 | Sessions (OIDC token handler), rate limits, routing |
| customer-service | Kotlin | 8081 | Customers, KYC cases, consents |
| payment-service | Java | 8082 | Transfers, saga state, idempotency keys |
| ledger-service | Java | 8083 | Accounts, holds, journal entries and postings |
| fraud-service | Rust | 8084 | Rules, scoring decisions (audit), velocity windows |
| insights-service | Python | 8085 | Transaction history and statements (read model) |
| notification-service | Go | 8086 | Preferences and deliveries |

Each service exposes `GET /health/live` and `GET /health/ready` (JVM services:
`/actuator/health/liveness` and `/actuator/health/readiness`) and returns errors as RFC 9457
problem documents.

## Communication

- Browser → gateway only, over HTTPS with an httpOnly session cookie.
- Gateway → services: REST described in [`contracts/openapi`](../contracts/openapi).
- Payment → fraud: gRPC described in [`contracts/proto`](../contracts/proto), 50 ms deadline.
- Payment → ledger: REST hold commands (`/v1/ledger/reservations`) under payment-service's own
  client-credentials identity, idempotent per transfer ([ADR 9](adr/0009-synchronous-ledger-commands-and-saga-recovery.md)).
- Events: each service writes an outbox row in the same transaction as its change; Debezium relays
  it to Kafka, keyed by aggregate id. Payloads are JSON on the wire today; the Avro schemas in
  [`contracts/avro`](../contracts/avro) are registered and validated, and Avro serialisation is
  planned. Each topic has `.retry` and `.dlq` companions.

## Transfer saga (Phase 3)

A recovery job resumes any transfer in `INITIATED`, `SCREENING`, `RESERVING` or `SETTLING` that
has not moved for 30 seconds.

```mermaid
stateDiagram-v2
    [*] --> INITIATED
    INITIATED --> SCREENING
    SCREENING --> RESERVING: approve
    SCREENING --> HELD_FOR_REVIEW: review
    SCREENING --> REJECTED: decline
    HELD_FOR_REVIEW --> RESERVING: analyst approves
    HELD_FOR_REVIEW --> REJECTED: analyst rejects
    RESERVING --> SETTLING: hold placed
    RESERVING --> FAILED: hold refused
    SETTLING --> COMPLETED: hold committed
    SETTLING --> FAILED: commit rejected, hold released
    COMPLETED --> [*]
    REJECTED --> [*]
    FAILED --> [*]
```
