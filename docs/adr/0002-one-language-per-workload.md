# 2. Choose each service's language by its workload

- Status: Accepted
- Date: 2026-12-11

## Context

The project exists to show where each language is the right tool. Choosing languages for variety
alone would undermine that.

## Decision

| Service | Language | Deciding property |
| --- | --- | --- |
| fraud-service | Rust | Synchronous on every transfer: stable p99, no GC pauses, memory safety, native ONNX |
| ledger-service, payment-service | Java | Transaction tooling, row locks, BigDecimal; one shared outbox and inbox library |
| customer-service | Kotlin | Sealed classes make the KYC state machine exhaustive at compile time |
| edge-gateway, notification-service | Go | Many concurrent connections at low memory; tiny static binaries |
| insights-service, fraud-ml | Python | Data and ML ecosystem; ONNX hands the model to Rust |
| web-app | TypeScript | Typed clients generated from OpenAPI |

Each choice must ship with evidence in the repository (a test or benchmark).

## Consequences

Five toolchains to maintain, mitigated by one CI pipeline with the same gates for every language,
shared contracts in `contracts/`, and Dependabot across all ecosystems.
