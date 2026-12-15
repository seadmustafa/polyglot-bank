# 3. Hand-built saga orchestrator

- Status: Accepted; amended by [ADR 9](0009-synchronous-ledger-commands-and-saga-recovery.md)
- Date: 2026-12-11

## Context

A transfer spans fraud, ledger and payment services with no distributed transaction. A workflow
engine such as Temporal would handle state, retries and timers.

## Decision

Build the orchestrator in payment-service: an explicit state machine persisted in `transfers` and
`saga_steps`, commands sent through the outbox, replies consumed through the inbox, deadlines
checked by a scheduler, and compensation for every step after the hold.

## Consequences

The pattern is visible and testable in plain code, which is the project's purpose. We own retry and
timeout logic. For production, Temporal (or a similar engine) is the recommended alternative and
would replace the scheduler and state tables.
