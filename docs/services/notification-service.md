# notification-service

Go · port 8086 · [source](../../services/notification-service)

## Responsibilities

- Turns customer and payment events into notifications a customer can read in the app and
  receive by e-mail ([ADR 10](../adr/0010-notifications-from-events.md)).
- Delivers e-mail with leases and back-off, so a slow or failing SMTP relay never blocks event
  consumption and two replicas never send the same mail.
- Pushes each new notification to the customer's open browser tabs as server-sent events, on
  whichever replica holds the connection ([ADR 17](../adr/0017-push-notifications-over-sse.md)).
- Looks up e-mail addresses with its own service identity (`pb-notification`, role
  `customer-contact`), so no address travels in an event.

## Interfaces

| Direction | Interface | Detail |
| --- | --- | --- |
| Offers | `GET /v1/notifications` | Customer; resolves the customer by relaying the token to `GET /v1/me` |
| Offers | `GET /v1/notifications/stream` | Customer; server-sent events `ready`, `notification`, `resync`; at most five per customer per replica |
| Uses | PostgreSQL `LISTEN notifications` | Every replica hears each committed notification |
| Consumes | `customer.events` | `CustomerRegistered`, `KycApproved`, `KycRejected` |
| Consumes | `payment.events` | `TransferInitiated` (remembers amount and destination), `TransferStateChanged` |
| Consumes and produces | `<topic>.retry`, `<topic>.dlq` | Back-off of 2 s, 10 s and 50 s, dead letter after four attempts |
| Uses | `GET /internal/v1/customers/{id}/contact` on customer-service | Client-credentials token |
| Uses | SMTP | Mailpit locally |
| Uses | Kafka as user `notification-service` | SASL/PLAIN over TLS; ACLs allow only its topics and `notification-` groups ([ADR 19](../adr/0019-kafka-sasl-ssl-and-acls.md)) |

| Event | Notification |
| --- | --- |
| `CustomerRegistered` | Welcome |
| `KycApproved`, `KycRejected` | Identity verified, or not |
| `TransferStateChanged` to `COMPLETED` | Money sent, with amount and the last four characters of the IBAN |
| `TransferStateChanged` to `FAILED`, `REJECTED` | Transfer did not go through |
| `TransferStateChanged` to `HELD_FOR_REVIEW` | Transfer is being checked |

## Data

```mermaid
erDiagram
    inbox {
        varchar event_id PK "outbox row id"
        varchar topic
        varchar event_type
        timestamptz processed_at
    }
    transfers {
        uuid transfer_id PK
        uuid customer_id
        varchar amount
        varchar currency
        varchar destination_last "last 4 of the IBAN"
    }
    notifications {
        uuid id PK
        uuid customer_id
        varchar kind
        varchar title
        varchar body
        uuid transfer_id
        timestamptz created_at
        varchar email_status "PENDING, SENT, FAILED"
        int email_attempts
        timestamptz next_attempt_at "lease and back-off"
        varchar email_error
    }
    transfers ||--o{ notifications : "described by"
```

The service stores no e-mail address; it fetches one when it sends and forgets it. Push needs no
table: the transaction that inserts a notification calls `pg_notify('notifications',
'<customer>:<id>')`, which PostgreSQL delivers to every listener only after the commit.

## Flows

```mermaid
sequenceDiagram
    autonumber
    participant K as Kafka payment.events
    participant N as notification-service
    participant DB as notification database
    participant KC as Keycloak
    participant C as customer-service
    participant M as SMTP relay
    K->>N: TransferStateChanged COMPLETED
    N->>DB: inbox row + notification PENDING (one transaction)
    N->>K: commit offset
    loop mailer, every few seconds
        N->>DB: lease due PENDING rows (next_attempt_at = now + lease)
        N->>KC: client-credentials token (cached)
        N->>C: GET /internal/v1/customers/{id}/contact
        C-->>N: e-mail address
        N->>M: send
        N->>DB: SENT, or attempt + 1 with back-off, FAILED after 5
    end
```

Push to an open tab, when the customer's stream is on another replica than the consumer:

```mermaid
sequenceDiagram
    autonumber
    participant A as replica A (consumer)
    participant DB as PostgreSQL
    participant B as replica B (holds the stream)
    actor T as Browser tab
    T->>B: GET /v1/notifications/stream (through nginx and the gateway)
    B-->>T: event: ready
    A->>DB: INSERT notification, pg_notify (one transaction), COMMIT
    DB-->>A: NOTIFY customer:id
    DB-->>B: NOTIFY customer:id
    B->>DB: load the notification (B holds a stream for this customer)
    B-->>T: event: notification, data: the notification
    Note over A: A holds no stream for this customer and skips it
```

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Duplicate event | Inbox primary key; no second notification |
| `TransferStateChanged` before `TransferInitiated` | Retried with back-off until the facts arrive |
| SMTP or customer-service down | Notification stays `PENDING`, retried with back-off, `FAILED` after five attempts; the in-app list is unaffected |
| Two replicas | The lease on `next_attempt_at` gives each row to one mailer at a time |
| Dead letters | `make replay-dlq` sends them back through the retry topic |
| Listener loses its database connection | On reconnect every stream gets `resync` and its tab reloads the list |
| A tab reads too slowly | After 32 queued messages it gets one `resync` instead of an unbounded queue; a write blocked for 10 s ends the stream |
| Stream open for four minutes | The service ends it; `EventSource` reconnects through the gateway with a fresh token |

## Run and test

```sh
cd services/notification-service && go test ./...
```

Tests run the consumers against an in-process Kafka (kfake) and a real PostgreSQL, including
retry, dead-letter and replay paths, and check that only committed notifications are announced.
The stream is tested behind a server whose write timeout is shorter than the stream. The
Playwright journey asserts that "Transfer sent" is pushed and reads the delivered mail from
Mailpit.
