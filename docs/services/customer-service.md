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
- Encrypts the e-mail address and display name with Vault Transit before storing them, and
  decrypts them after reading; the key never leaves Vault
  ([ADR 18](../adr/0018-pii-encryption-with-vault-transit.md)).
- Gives notification-service a customer's e-mail address through an internal endpoint that only
  the `customer-contact` service role may call ([ADR 10](../adr/0010-notifications-from-events.md)).

## Interfaces

| Direction | Interface | Caller or target |
| --- | --- | --- |
| Offers | `GET /v1/me` | Customer (through the gateway), ledger, payment and insights with the customer's token |
| Offers | `POST /v1/me/kyc` | Customer |
| Offers | `GET /internal/v1/customers/{customerId}/contact` | notification-service, role `customer-contact` |
| Publishes | `customer.events`: `CustomerRegistered`, `KycApproved`, `KycRejected` | Through the outbox and Debezium |
| Uses | Vault `transit/encrypt/pii`, `transit/decrypt/pii` | AppRole `customer-service`, allowed those two paths only |

Event schemas are in [`contracts/avro/customer`](../../contracts/avro/customer).

## Data

```mermaid
erDiagram
    customers {
        uuid id PK
        varchar subject UK "Keycloak subject"
        varchar email "Vault ciphertext"
        varchar display_name "Vault ciphertext"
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

`email` and `display_name` hold `vault:v1:…` ciphertexts; a copy of the table reveals no names
or addresses. Rows written before encryption are encrypted at start-up by `PiiBackfill`. The
outbox row is written in the same transaction as the change it announces; Debezium reads it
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
| Vault down or refusing the token | `503`; the service signs in again once, and never stores PII in the clear instead |

## Run and test

```sh
cd services/customer-service && ./gradlew test
```

Tests use Testcontainers PostgreSQL and a real Vault prepared by the platform's own
[`init-transit.sh`](../../platform/vault/init-transit.sh): they check that only ciphertexts reach
the table and that the backfill encrypts older rows. The Vault conversation (sign-in, re-sign-in
after a refusal, failing closed) is tested against a scripted server, and ArchUnit keeps the
domain free of Spring and adapter imports.
