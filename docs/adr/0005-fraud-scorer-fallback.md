# 5. Fallback when the fraud scorer is unavailable

- Status: Accepted
- Date: 2026-12-11

## Context

The fraud check is synchronous with a 50 ms deadline. When the scorer times out or is down, the
saga must still decide.

## Decision

Below a configurable amount, continue the transfer and flag it (`fallback = true` on
`FraudDecisionRecorded`) for retrospective scoring. At or above it, hold the transfer for review.

## Consequences

Small payments keep flowing during an outage; large ones fail safe. The threshold is a business
setting and is audited. Retrospective scoring of flagged transfers is a Phase 3 task.
