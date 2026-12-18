# ledger-service

Java, Spring Boot · port 8083 · [source](../../services/ledger-service)

## Responsibilities

- Opens current accounts in TRY or EUR for customers whose KYC is approved, giving each a unique
  account number and IBAN. The KYC check calls customer-service with the customer's token
  ([ADR 7](../adr/0007-kyc-check-by-token-relay.md)).
- Keeps the books: every money movement is a journal transaction whose postings sum to zero per
  currency. Balances are derived from postings and holds, never stored as a mutable number.
- Places, commits and releases holds (reservations) for transfers, enforcing account status,
  available balance and the daily transfer limit under a row lock.
- Takes deposits so a demo account can be funded.

## Interfaces

| Direction | Interface | Caller |
| --- | --- | --- |
| Offers | `GET /v1/accounts`, `POST /v1/accounts` (`Idempotency-Key`) | Customer |
| Offers | `GET /v1/accounts/{accountId}` | Customer; booked and available balance |
| Offers | `POST /v1/accounts/{accountId}/deposits` (`Idempotency-Key`) | Customer |
| Offers | `POST /v1/ledger/reservations` | payment-service, role `ledger-commands` |
| Offers | `POST /v1/ledger/reservations/{transferId}/commit` and `/release` | payment-service, role `ledger-commands` |
| Uses | `GET /v1/me` on customer-service | Token relay, KYC status |
| Publishes | `ledger.events`: `AccountOpened`, `FundsDeposited`, `FundsReserved`, `ReservationCommitted`, `ReservationReleased` | Through the outbox and Debezium |

`POST /v1/accounts/{accountId}/freeze` and `/unfreeze` are in the
[public contract](../../contracts/openapi/public-api.v1.yaml) but not built; the `FROZEN` status
can be set only in the database today.

## Data

```mermaid
erDiagram
    accounts {
        uuid id PK
        varchar owner_subject "Keycloak subject"
        uuid customer_id
        bigint account_number UK "from account_number_seq"
        varchar iban UK
        varchar currency "TRY or EUR"
        varchar status "ACTIVE, FROZEN, CLOSED"
        numeric daily_transfer_limit
        timestamptz opened_at
        bigint version
    }
    journal_transactions {
        uuid id PK
        varchar kind "DEPOSIT or TRANSFER"
        varchar reference UK "idempotency anchor"
        timestamptz created_at
    }
    journal_postings {
        bigint id PK
        uuid journal_id FK
        uuid account_id FK "or system_account"
        varchar system_account "for example deposit clearing"
        varchar direction "DEBIT or CREDIT"
        numeric amount "always positive"
        varchar currency
    }
    reservations {
        uuid transfer_id PK
        uuid account_id FK
        numeric amount
        varchar currency
        varchar status "ACTIVE, COMMITTED, RELEASED"
        timestamptz created_at
        timestamptz updated_at
    }
    idempotency_keys {
        varchar owner_subject PK
        varchar idem_key PK
        varchar request_hash
        uuid account_id FK
        timestamptz created_at
    }
    funding_requests {
        varchar owner_subject PK
        varchar idem_key PK
        varchar request_hash
        uuid journal_id
        numeric booked_balance
        numeric available_balance
        timestamptz created_at
    }
    outbox {
        uuid id PK
        varchar aggregateid "account id, the Kafka key"
        varchar type
        jsonb payload
        timestamptz occurred_at
        varchar traceparent
    }
    accounts ||--o{ journal_postings : "is posted to"
    journal_transactions ||--|{ journal_postings : "balances to zero"
    accounts ||--o{ reservations : "holds"
    accounts ||--o{ idempotency_keys : "opened by"
```

Each posting names either an account or a system account, never both (a check constraint).
Available balance is booked balance minus active reservations.

## Flows

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: reserve (balance, limit and status checked)
    ACTIVE --> COMMITTED: commit, journal posted
    ACTIVE --> RELEASED: release (compensation)
    COMMITTED --> [*]
    RELEASED --> [*]
```

A commit locks both accounts in id order, so two transfers in opposite directions cannot
deadlock. Reserving, committing and releasing are idempotent per transfer id: a repeated call
returns the recorded outcome. The full saga is in [payment-service](payment-service.md#flows).

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| KYC not approved, or account cap reached | `403` or `409`; no account is opened |
| Insufficient funds, limit exceeded, source not active | `409` with a code (`INSUFFICIENT_FUNDS`, `LIMIT_EXCEEDED`, `ACCOUNT_FROZEN`); no hold is placed |
| Destination missing, frozen or in another currency at commit | `404` or `409` with `DESTINATION_UNAVAILABLE`; payment-service releases the hold |
| A command that contradicts an earlier one for the same transfer | `409` `TRANSFER_CONFLICT` |
| customer-service down when opening an account | `503`; nothing is written |
| Same `Idempotency-Key`, different body | `422`; same key and body returns the first result |
| Kafka or Debezium down | Commands succeed; events wait in the outbox |

## Run and test

```sh
cd services/ledger-service && ./gradlew test
```

Testcontainers tests run concurrent reservations against one account and check that no
combination overdraws it or breaks the zero-sum rule; ArchUnit guards the hexagonal layers.
