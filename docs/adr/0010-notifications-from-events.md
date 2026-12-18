# 10. Notifications from events, with an inbox, retry topics and a dead-letter topic

- Status: Accepted; the in-app list is pushed instead of polled since [ADR 17](0017-push-notifications-over-sse.md)
- Date: 2026-12-15

## Context

Customers should hear about their identity check and their transfers by e-mail and in the app.
The information is already published: customer-service and payment-service write outbox events
that Debezium relays to `customer.events` and `payment.events` ([ADR 4](0004-outbox-relay-with-debezium.md)).
Three problems need an answer:

- Kafka delivers at least once, and a dead letter may be replayed: the same event can arrive
  twice and must not send two e-mails.
- An event that fails (database down, an event that arrives before the one describing its
  transfer) must not block its partition, and must not be lost.
- Events carry ids and codes only, never personal data. The e-mail address has to come from
  somewhere else.

## Decision

- **notification-service (Go)** consumes both topics. Each event is applied in one PostgreSQL
  transaction together with an **inbox** row keyed by the outbox event id; a repeated id is
  skipped. The service keeps what it needs to describe a transfer from `TransferInitiated`
  (amount, currency, last four IBAN digits).
- **Retries do not block the partition.** A failed event is copied to `<topic>.retry` with
  `x-attempt`, `x-original-topic` and `x-not-before` headers, and the main consumer moves on. A
  second consumer group works through the retry topics after 2 s, 10 s and 50 s. After four
  attempts, or at once for a malformed payload, the event goes to `<topic>.dlq` (kept 28 days).
  `make replay-dlq TOPIC=…` sends dead letters back to their topic; the inbox makes that safe.
- **E-mail is delivered from a table, not from the consumer.** The notification row is the
  delivery queue: a dispatcher leases due rows, sends them and records the result, with back-off
  and a final `FAILED` after five attempts. A crash between consuming and sending loses nothing.
- **Contact details are looked up on demand**, under the service's own identity: a Keycloak
  client-credentials client `pb-notification` with the role `customer-contact`, allowed only on
  customer-service's `/internal/v1/customers/{id}/contact`. Events stay free of personal data.
- Customers read their notifications through `GET /v1/notifications`; the service resolves the
  caller by relaying their token to customer-service `/v1/me` ([ADR 7](0007-kyc-check-by-token-relay.md)).

## Consequences

- Exactly-once effects per event (inbox), at-least-once e-mail delivery (an e-mail can repeat only
  if the process dies between sending and recording it).
- A poison message costs one dead letter, not a stuck consumer; operators see it on the DLQ topic.
- The in-app list refreshes by polling every five seconds. Push (server-sent events) would need
  long-lived connections through the gateway and is left for later.
- One more confidential client and secret (`PB_NOTIFICATION_CLIENT_SECRET`, made by `make env`).
