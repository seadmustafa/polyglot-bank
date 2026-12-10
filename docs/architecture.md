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
- Everything else: Avro events on Kafka, described in [`contracts/avro`](../contracts/avro), keyed
  by aggregate id. Each topic has `.retry` and `.dlq` companions.

## Transfer saga (Phase 3)

```mermaid
stateDiagram-v2
    [*] --> INITIATED
    INITIATED --> SCREENING
    SCREENING --> RESERVING: approve
    SCREENING --> HELD_FOR_REVIEW: review
    SCREENING --> REJECTED: decline
    HELD_FOR_REVIEW --> RESERVING: analyst approves
    HELD_FOR_REVIEW --> REJECTED: analyst rejects
    RESERVING --> SETTLING: FundsReserved
    RESERVING --> FAILED: FundsReservationRejected
    SETTLING --> COMPLETED: ReservationCommitted
    SETTLING --> FAILED: commit rejected, hold released
    COMPLETED --> [*]
    REJECTED --> [*]
    FAILED --> [*]
```
