# 7. Ledger checks KYC by relaying the caller's token (Phase 2)

- Status: Accepted
- Date: 2026-12-12

## Context

Opening an account requires approved KYC, which the customer service owns. The planned design is
event-carried state: the ledger keeps its own copy of KYC outcomes from `customer.events`. That
needs the outbox relay (Debezium) and Kafka consumers, which arrive in Phase 3.

## Decision

For Phase 2 the ledger calls `GET /v1/me` on the customer service with the caller's own access
token (token relay), outside any database transaction, with a 1 s connect and 2 s read timeout.
The customer service authorises the call exactly as if the user made it, so the ledger needs no
extra privileges. Both services already write their events to an outbox table in Debezium's
format.

## Consequences

Opening an account depends on the customer service being up (a 503 problem otherwise). In Phase 3
the ledger switches to consuming `KycApproved` events and the synchronous call is removed; the
outbox rows written since Phase 2 are relayed then.
