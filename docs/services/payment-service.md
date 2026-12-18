# payment-service

Java, Spring Boot · port 8082 · [source](../../services/payment-service)

## Responsibilities

- Accepts transfers between Polyglot Bank accounts in the same currency, exactly once per
  `Idempotency-Key`.
- Orchestrates the transfer saga: screen with fraud-service, hold funds, settle, and release the
  hold when settling is refused ([ADR 3](../adr/0003-hand-built-saga-orchestrator.md)).
- Calls the ledger synchronously with its own service identity (`pb-payment`, role
  `ledger-commands`) and resumes any transfer a crash or outage left in flight
  ([ADR 9](../adr/0009-synchronous-ledger-commands-and-saga-recovery.md)).
- Falls back when the fraud scorer is late or down: small transfers continue with a flag, larger
  ones wait for an analyst ([ADR 5](../adr/0005-fraud-scorer-fallback.md)).
- Serves the analyst queue of held transfers and records every decision with who made it.

## Interfaces

| Direction | Interface | Detail |
| --- | --- | --- |
| Offers | `POST /v1/transfers` (`Idempotency-Key`) | Customer; runs the saga as far as it can, then answers `202` with the state and `Idempotent-Replayed` |
| Offers | `GET /v1/transfers`, `GET /v1/transfers/{transferId}` | Customer, own transfers only |
| Offers | `GET /v1/fraud/reviews`, `POST /v1/fraud/reviews/{transferId}/decision` | Role `analyst` |
| Uses | `GET /v1/me` on customer-service | Token relay; resolves the customer id and KYC status |
| Uses | `FraudService.ScoreTransfer` on fraud-service | gRPC, 50 ms deadline ([proto](../../contracts/proto/polyglotbank/fraud/v1/fraud.proto)) |
| Uses | `/v1/ledger/reservations` on ledger-service | Reserve, commit, release; client-credentials token |
| Publishes | `payment.events`: `TransferInitiated`, `TransferStateChanged` | Through the outbox and Debezium |

Step-up MFA for large transfers, described in the original plan, is not built.

## Data

```mermaid
erDiagram
    transfers {
        uuid id PK
        varchar owner_subject
        uuid customer_id
        uuid source_account_id
        varchar destination_iban
        numeric amount
        varchar currency "TRY or EUR"
        varchar reference
        varchar state "see the state diagram"
        varchar failure_reason
        double fraud_score
        boolean fraud_fallback
        timestamptz created_at
        timestamptz updated_at
    }
    idempotency_keys {
        varchar owner_subject PK
        varchar idem_key PK
        varchar request_hash
        uuid transfer_id UK
        timestamptz created_at
    }
    saga_steps {
        uuid id PK
        uuid transfer_id FK
        varchar step_name
        varchar status "STARTED, COMPLETED, FAILED, COMPENSATED"
        int attempt
        jsonb detail
        timestamptz started_at
        timestamptz completed_at
    }
    fraud_reviews {
        uuid transfer_id PK
        double score
        varchar reason_codes
        varchar model_version
        timestamptz held_at
        varchar decision "APPROVE or REJECT, null while pending"
        varchar note
        varchar decided_by
        timestamptz decided_at
    }
    outbox {
        uuid id PK
        varchar aggregateid "transfer id, the Kafka key"
        varchar type
        jsonb payload
        timestamptz occurred_at
        varchar traceparent
    }
    transfers ||--|| idempotency_keys : "created by"
    transfers ||--o{ saga_steps : "audit trail"
    transfers ||--o| fraud_reviews : "held for"
    transfers ||--o{ outbox : "announces"
```

`saga_steps` is the audit trail of every step and attempt; `transfers.state` is the single
source of truth the recovery job reads.

## Flows

```mermaid
stateDiagram-v2
    [*] --> INITIATED: POST /v1/transfers
    INITIATED --> SCREENING
    SCREENING --> RESERVING: APPROVE, or fallback within the limit
    SCREENING --> HELD_FOR_REVIEW: REVIEW, or fallback above the limit
    SCREENING --> REJECTED: DECLINE
    HELD_FOR_REVIEW --> RESERVING: analyst approves
    HELD_FOR_REVIEW --> REJECTED: analyst rejects
    RESERVING --> SETTLING: hold placed
    RESERVING --> FAILED: insufficient funds, limit, source not active
    SETTLING --> COMPLETED: committed
    SETTLING --> FAILED: destination refused, hold released
    COMPLETED --> [*]
    REJECTED --> [*]
    FAILED --> [*]
```

Happy path:

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant G as edge-gateway
    participant P as payment-service
    participant CU as customer-service
    participant F as fraud-service
    participant L as ledger-service
    C->>G: POST /v1/transfers, Idempotency-Key
    G->>P: Bearer customer token
    P->>CU: GET /v1/me (token relay)
    P->>P: Save transfer INITIATED, key, TransferInitiated (one transaction)
    P->>F: ScoreTransfer (50 ms deadline)
    F-->>P: APPROVE, score, reason codes
    P->>L: POST /v1/ledger/reservations (service token)
    L-->>P: FundsReserved
    P->>L: POST .../{transferId}/commit
    L-->>P: ReservationCommitted
    P->>P: COMPLETED, TransferStateChanged
    P-->>G: 202 Accepted, transfer id
    G-->>C: 202 Accepted
```

Compensation, when the destination is refused at commit:

```mermaid
sequenceDiagram
    autonumber
    participant P as payment-service
    participant L as ledger-service
    P->>L: POST .../{transferId}/commit
    L-->>P: 409 DESTINATION_UNAVAILABLE
    P->>L: POST .../{transferId}/release
    L-->>P: ReservationReleased
    P->>P: FAILED (DESTINATION_UNAVAILABLE), TransferStateChanged
```

The fraud review journey is in [journeys.md](../journeys.md#fraud-review).

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Same key, same body | The first transfer is returned; nothing is sent twice |
| Same key, different body | `422` |
| Fraud scorer late or down | Up to 1,000 TRY or 100 EUR: continue with `fraud_fallback = true`; above that, `HELD_FOR_REVIEW` |
| Ledger or Keycloak down mid-saga | The transfer stays in flight; the recovery job (every 15 s, for transfers idle over 30 s) claims it and repeats the idempotent ledger call |
| Two recovery workers | A conditional update lets exactly one claim each transfer |
| Kafka or Debezium down | Transfers complete; events wait in the outbox |

## Run and test

```sh
cd services/payment-service && ./gradlew test
```

`TransferApiIntegrationTest` runs the API on Testcontainers PostgreSQL with stubbed neighbours and
covers idempotent replay, compensation, the fraud fallback, recovery after a ledger outage, analyst
access and trace propagation into events. The Playwright chaos journeys stop the ledger and Kafka during
real transfers ([testing.md](../testing.md)).
