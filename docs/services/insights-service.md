# insights-service

Python, FastAPI · port 8085 · [source](../../services/insights-service)

## Responsibilities

- Builds the read side: a projection of `ledger.events` into accounts, booked entries and holds
  ([ADR 11](../adr/0011-read-side-from-ledger-events.md)).
- Serves transaction history with filters and cursor paging, and monthly statements with opening
  and closing balances, without touching the ledger's database.
- Applies every event exactly once, and keeps the partition moving when an event cannot be applied
  yet: the event goes to a retry topic and, after the last attempt, to a dead-letter topic.

## Interfaces

| Direction | Interface | Detail |
| --- | --- | --- |
| Offers | `GET /v1/transactions?accountId&from&to&cursor&limit` | Customer; `limit` 1 to 100, default 25 |
| Offers | `GET /v1/statements?accountId&month=YYYY-MM` | Customer |
| Uses | `GET /v1/me` on customer-service | Token relay; only the account's owner may read it |
| Consumes | `ledger.events` | `AccountOpened`, `FundsDeposited`, `FundsReserved`, `ReservationCommitted`, `ReservationReleased` |
| Consumes and produces | `ledger.events.retry`, `ledger.events.dlq` | Back-off of 2 s, 10 s and 50 s, then dead letter |
| Uses | Kafka as user `insights-service` | SASL/PLAIN over TLS; ACLs allow only `ledger.events` and its copies ([ADR 19](../adr/0019-kafka-sasl-ssl-and-acls.md)) |

## Data

```mermaid
erDiagram
    accounts {
        uuid account_id PK
        uuid customer_id
        varchar iban
        varchar currency
        timestamptz opened_at
    }
    entries {
        uuid entry_id PK "derived from event id, account, direction"
        bigint seq UK "paging order"
        uuid account_id
        varchar direction "IN or OUT"
        numeric amount
        varchar currency
        varchar category "DEPOSIT or TRANSFER"
        uuid transfer_id
        uuid counterparty_account_id
        timestamptz booked_at
        varchar event_id
    }
    holds {
        uuid transfer_id PK
        uuid account_id
        numeric amount
        varchar currency
        varchar state "ACTIVE, COMMITTED, RELEASED"
        timestamptz updated_at
    }
    inbox {
        varchar event_id PK "outbox row id"
        varchar topic
        varchar event_type
        timestamptz processed_at
    }
    accounts ||--o{ entries : "booked to"
    accounts ||--o{ holds : "reserved on"
```

There are no foreign keys: events of different accounts can arrive in any order across
partitions. `entry_id` is derived from the event, so a replayed event cannot book twice even
without the inbox.

## Flows

```mermaid
sequenceDiagram
    autonumber
    participant K as Kafka ledger.events
    participant I as insights-service
    participant DB as insights database
    participant R as ledger.events.retry
    K->>I: ReservationCommitted
    I->>DB: BEGIN, insert inbox row
    alt already in inbox
        I->>DB: ROLLBACK (duplicate, skip)
    else amount known
        I->>DB: book OUT and IN entries, mark hold COMMITTED, COMMIT
    else FundsReserved not seen yet
        I->>DB: ROLLBACK
        I->>R: copy with attempt 2, not before now + 2 s
    end
    I->>K: commit offset
```

`ReservationCommitted` takes its amount from the hold when the event itself has none, which is
why an early commit is retried rather than dropped.

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Event applied twice | Inbox primary key and derived `entry_id` make the second a no-op |
| Event out of order | Retried with back-off; after four attempts it is a dead letter |
| Malformed event | Dead letter at once |
| Dead letters to replay | `make replay-dlq` moves them to the retry topic, never back to `ledger.events` |
| Ledger and projection disagree | `make reconcile` compares totals per account ([operations.md](../operations.md)) |

## Run and test

```sh
cd services/insights-service && uv run pytest
```

Tests apply event sequences to a real PostgreSQL (out of order, duplicated, malformed), check
cursor paging and statement arithmetic, and run the API through FastAPI's test client.
