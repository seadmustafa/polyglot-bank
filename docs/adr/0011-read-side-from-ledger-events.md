# 11. The read side follows the ledger's events

- Status: Accepted
- Date: 2026-12-16

## Context

Customers want their account history and a monthly statement. The ledger is the system of record
and is built for writes: double-entry postings, holds and optimistic locking. Paging through
history with running balances, and summing a month, are reads that should not load it, and the
roadmap names a separate read side (CQRS) owned by insights-service (Python).

The ledger already publishes everything that changes a balance through its outbox
([ADR 4](0004-outbox-relay-with-debezium.md)): `AccountOpened`, `FundsDeposited`, `FundsReserved`,
`ReservationCommitted` and `ReservationReleased` on `ledger.events`. Two gaps remained:
`FundsReserved` and `ReservationCommitted` did not carry the amount, and nothing yet checked that
a read model agrees with the ledger.

## Decision

- **insights-service projects `ledger.events` only.** It does not read payment or customer events:
  the ledger alone decides what was booked. The ledger now puts `amount` and `currency` on
  `FundsReserved` and `ReservationCommitted`, so each event can be projected on its own.
- **Own database, plain tables, no foreign keys.** `insights_db` holds `accounts`, `entries` (one
  row per booked movement, `IN` or `OUT`, with a deterministic id) and `holds`. Events can arrive
  out of order after a retry, so an entry may land before its account, and a hold never moves
  back from `COMMITTED` or `RELEASED` to `ACTIVE`.
- **Same delivery guarantees as notifications** ([ADR 10](0010-notifications-from-events.md)):
  every event is applied in one transaction with an inbox row; a failure goes to
  `ledger.events.retry` (2 s, 10 s, 50 s) and then `ledger.events.dlq`. insights-service is the
  only consumer of `ledger.events.retry`. `make replay-dlq TOPIC=ledger.events` replays dead
  letters into that retry topic, not into `ledger.events`, so a replay reaches the read side only
  and never another consumer that subscribes to the ledger's events later.
- **Reads go through the gateway.** `GET /v1/transactions` (cursor pages, newest first, with the
  balance after each entry) and `GET /v1/statements?month=YYYY-MM` (opening and closing balance,
  money in and out) are routed by the edge gateway to insights-service. The caller is resolved by
  relaying their token to customer-service `/v1/me` ([ADR 7](0007-kyc-check-by-token-relay.md));
  an account that is not theirs is a 404.
- **Months and days are UTC.** A statement covers the first to the last day of a UTC month.
- **The exit gate is reconciliation.** `scripts/reconcile.sh` (`make reconcile`) compares, per
  account, the booked balance and the sum of active holds in `ledger_db` with the read model, and
  fails on any difference. CI runs it after the end-to-end tests.

## Consequences

- History and statements never touch the ledger's tables or locks; the ledger stays the only
  writer of money.
- The read side is eventually consistent: a booking shows up after Debezium and Kafka deliver it,
  usually within seconds. The web app says so and refreshes every five seconds.
- The read model can be rebuilt by replaying `ledger.events` from the start into an empty
  database, but only while Kafka still holds every event: the topic keeps seven days. A full
  rebuild after that needs a snapshot from the ledger or longer retention, which is left for a
  later phase.
- Statements in Istanbul time (UTC+3) would differ from UTC months at the edges; the API names
  its period so clients can show it.
