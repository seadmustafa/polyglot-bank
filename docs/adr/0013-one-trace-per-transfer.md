# 13. One trace per transfer, across HTTP, gRPC and Kafka

- Status: Accepted
- Date: 2026-12-16

## Context

A transfer crosses six processes in four languages: the gateway (Go), payment-service and
ledger-service (Java), fraud-service (Rust) over gRPC, then customer-service (Kotlin),
notification-service (Go) and insights-service (Python) through Kafka events that Debezium relays
from transactional outboxes ([ADR 4](0004-outbox-relay-with-debezium.md)). Until Phase 5 each
service logged on its own; following one transfer meant matching request ids by hand, and nothing
connected an event back to the request that caused it.

Two constraints shape the design. The gateway is the bank's only public endpoint, so whatever trace
context a browser sends is attacker-controlled. And the outbox relay is asynchronous: the code that
publishes an event is not running when the event reaches Kafka.

## Decision

- **OpenTelemetry everywhere, W3C trace context on the wire, OTLP/HTTP out.** Each service uses its
  ecosystem's own integration: the Go platform library (`libs/go-platform/telemetry`), Spring Boot's
  OpenTelemetry starter on the JVM, `tracing-opentelemetry` in Rust and the OpenTelemetry SDK in
  Python. Every service exports to `OTEL_EXPORTER_OTLP_ENDPOINT`; with none set, telemetry is a
  no-op, so tests and local runs need no collector.
- **The gateway starts every trace.** Its server spans are public endpoints: a client's
  `traceparent` becomes a span link, never a parent, so a client cannot pick trace ids or force
  sampling. The gateway drops a client's `baggage` before its server span reads it, strips
  `traceparent`, `tracestate` and `baggage` before proxying, and the transport writes its own.
- **Trace context goes through the outbox.** Each outbox table has a `traceparent` column, filled
  in the same transaction as the event from the span that wrote it. Debezium's EventRouter places
  it as a Kafka header, and consumers continue the trace from it, so a transfer, its ledger
  postings, its notification and its insights update share one trace id.
- **Span and metric names stay low-cardinality.** Server spans are named after the matched route,
  never the raw path; probes and build info are not traced.
- **Logs carry the trace.** Access logs and service logs include `trace_id` and `span_id`, so a log
  line opens its trace in Grafana and back. fraud-service records them on its request span, so its
  JSON lines carry them under `span`; it makes spans even when none are exported, so its logs keep
  the caller's trace in local runs too.

## Consequences

- The SLOs ([ADR 14](0014-slos-and-the-performance-gate.md)) are computed from the same OTLP
  histograms that the traces come from, and CI checks that a transfer under load leaves one trace
  across the gateway, payment, fraud, ledger, notification and insights services
  (`scripts/check-traces.sh`).
- The outbox `traceparent` column is a schema change in customer, payment and ledger services
  (Flyway V3 and V4). Upgrade order matters: migrate and deploy the services before changing the
  connector configuration that reads the column (docs/operations.md).
- Events written before the change have no trace header; consumers then start a new trace.
- The fraud decision cache, which made retries idempotent, was unbounded. While adding its
  telemetry we bounded it (`FRAUD_DECISION_CACHE_SIZE`, oldest first out) so a flood of distinct
  transfer ids cannot exhaust memory.
- Tracing costs a little latency and memory per request. The fraud-service benchmark
  (`benches/scoring.rs`) and the k6 suite keep that cost visible.
