# customer-service

Kotlin, Spring Boot · port 8081 · [source](../../services/customer-service)

## Responsibilities

- Creates the customer record the first time a signed-in subject calls `GET /v1/me`; concurrent
  first calls produce one customer and one `CustomerRegistered` event.
- Runs identity verification (KYC) through a `KycVerifier` port. The bundled adapter is a
  deterministic stub: it approves every upload except two reserved document ids, one that goes to
  manual review and one that is rejected for a selfie mismatch.
- Answers "is this customer approved?" for other services, which relay the customer's token
  ([ADR 7](../adr/0007-kyc-check-by-token-relay.md)).
- Gives notification-service a customer's e-mail address through an internal endpoint that only
  the `customer-contact` service role may call ([ADR 10](../adr/0010-notifications-from-events.md)).

## Interfaces

| Direction | Interface | Caller or target |
| --- | --- | --- |
| Offers | `GET /v1/me` | Customer (through the gateway), ledger, payment and insights with the customer's token |
| Offers | `POST /v1/me/kyc` | Customer |
| Offers | `GET /internal/v1/customers/{customerId}/contact` | notification-service, role `customer-contact` |
| Publishes | `customer.events`: `CustomerRegistered`, `KycApproved`, `KycRejected` | Through the outbox and Debezium |

Event schemas are in [`contracts/avro/customer`](../../contracts/avro/customer).

## Data

```mermaid
erDiagram
    customers {
        uuid id PK
        varchar subject UK "Keycloak subject"
        varchar email "PII"
        varchar display_name "PII"
        varchar kyc_status "AWAITING_DOCUMENTS, IN_REVIEW, APPROVED, REJECTED"
        boolean kyc_manual_review
        varchar kyc_rejection_reason "set only when REJECTED"
        timestamptz created_at
        timestamptz updated_at
        bigint version "optimistic lock"
    }
    outbox {
        uuid id PK
        varchar aggregatetype "customer"
        varchar aggregateid "customer id, the Kafka key"
        varchar type "event type"
        jsonb payload
        timestamptz occurred_at
        varchar traceparent
    }
    customers ||--o{ outbox : "state change writes"
```

The outbox row is written in the same transaction as the change it announces; Debezium reads it
from the `outbox_publication` publication ([ADR 4](../adr/0004-outbox-relay-with-debezium.md)).

## Flows

```mermaid
stateDiagram-v2
    [*] --> AWAITING_DOCUMENTS: first GET /v1/me
    AWAITING_DOCUMENTS --> APPROVED: verifier approves
    AWAITING_DOCUMENTS --> IN_REVIEW: verifier escalates
    AWAITING_DOCUMENTS --> REJECTED: verifier rejects
    APPROVED --> [*]
    REJECTED --> [*]
```

A submission is accepted once, while the status is `AWAITING_DOCUMENTS`. Resolving a manual
review is not built: an escalated customer stays `IN_REVIEW`, which is what the stub's escalation
id is for in tests.

The onboarding journey across services is in [journeys.md](../journeys.md#onboarding).

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Two first calls race | Unique `subject` decides; the loser reads the winner's row, one event is written |
| Kafka or Debezium down | Writes succeed; events wait in the outbox and are published when the relay is back |
| KYC submitted twice | The second submission is refused with `409` once a decision exists |
| Internal endpoint without the role | `403`; customers cannot reach `/internal` through the gateway |

## Run and test

```sh
cd services/customer-service && ./gradlew test
```

Tests use Testcontainers PostgreSQL for the repository and the outbox, and ArchUnit keeps the
domain free of Spring and adapter imports.
