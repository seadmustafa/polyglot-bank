# Architecture

The short version of how Polyglot Bank fits together, kept next to the code. Decisions and their
reasons are in the [ADRs](adr); diagrams are in the [README](../README.md#architecture). Each
service has its own page in [services](services/README.md), with its data model and flows, and the
journeys across services are in [journeys.md](journeys.md).

## Services

| Service | Language | Port | Owns (database) | Status |
| --- | --- | --- | --- | --- |
| web-app | TypeScript, React | 5173 | — | Done |
| edge-gateway | Go | 8080 | Sessions in Valkey (OIDC token handler), rate limits, routing | Done |
| customer-service | Kotlin | 8081 | Customers and KYC (`customer_db`) | Done |
| payment-service | Java | 8082 | Transfers, saga state, fraud reviews, idempotency keys (`payment_db`) | Done |
| ledger-service | Java | 8083 | Accounts, journal, postings, holds (`ledger_db`) | Done |
| fraud-service | Rust | 8084 (HTTP), 9090 (gRPC) | Scoring by rules and an ONNX model; recent behaviour per customer in memory | Done |
| notification-service | Go | 8086 | Inbox, transfer summaries, notifications (`notification_db`) | Done |
| insights-service | Python | 8085 | Read side: accounts, entries and holds projected from `ledger.events` (`insights_db`) | Done |

Each service exposes liveness and readiness (`/health/live`, `/health/ready`; JVM services
`/actuator/health/liveness` and `/actuator/health/readiness`) and returns errors as RFC 9457
problem documents. Each service owns its database and a least-privilege role
([`init-databases.sh`](../platform/postgres/init-databases.sh)); no service reads another's tables.

## Communication

| From → to | How | Identity | Contract |
| --- | --- | --- | --- |
| Browser → gateway | HTTPS, `__Host-` session cookie, CSRF header | Session | [`public-api.v1.yaml`](../contracts/openapi/public-api.v1.yaml) |
| Gateway → customer, ledger, payment, notification, insights | REST | Customer's access token (relayed) | same |
| Ledger → customer (KYC check) | REST `/v1/me` | Customer's token ([ADR 7](adr/0007-kyc-check-by-token-relay.md)) | same |
| Payment → fraud | gRPC `Score`, 50 ms deadline | internal network | [`fraud.proto`](../contracts/proto/polyglotbank/fraud/v1/fraud.proto) |
| Payment → ledger (holds) | REST `/v1/ledger/reservations` | `pb-payment`, role `ledger-commands` ([ADR 9](adr/0009-synchronous-ledger-commands-and-saga-recovery.md)) | internal |
| Notification, insights → customer (`/v1/me`) | REST | Customer's token, relayed | same |
| Notification → customer (contact) | REST `/internal/v1/customers/{id}/contact` | `pb-notification`, role `customer-contact` ([ADR 10](adr/0010-notifications-from-events.md)) | internal |
| Services → Kafka | Outbox table → Debezium → topic | Postgres logical replication | [`contracts/avro`](../contracts/avro) |

Service identities are Keycloak client-credentials clients defined in the
[realm](../platform/keycloak/realm-polyglot-bank.json); their secrets are generated into `.env`.
A customer token can never use the service roles, and a service identity cannot use customer
endpoints as anyone but the customer named in a command.

## Events

Every event is written to an `outbox` table in the same transaction as the change it describes,
then relayed by Debezium (`outbox_publication`, one connector per database, see
[`register-outbox-connectors.sh`](../platform/kafka/register-outbox-connectors.sh)). The record
key is the aggregate id, so one aggregate's events stay in order; headers carry the event `id`,
`eventType` and `occurredAt`. Payloads are JSON and carry ids and codes only, never personal data.
The Avro schemas in `contracts/avro` are registered and validated; Avro serialisation on the wire
is planned.

| Topic | Producer | Events | Consumers |
| --- | --- | --- | --- |
| `customer.events` | customer-service | CustomerRegistered, KycApproved, KycRejected | notification-service |
| `ledger.events` | ledger-service | AccountOpened, FundsDeposited, FundsReserved, ReservationCommitted, ReservationReleased (holds carry amount and currency) | insights-service |
| `payment.events` | payment-service | TransferInitiated, TransferStateChanged (with failure reason) | notification-service |
| `ledger.commands`, `fraud.decisions` | — | created for later use | — |

Every topic has `.retry` and `.dlq` companions ([`create-topics.sh`](../platform/kafka/create-topics.sh)).
Consumers apply each event once through an inbox table and never block a partition on a failure:
see [ADR 10](adr/0010-notifications-from-events.md) and the [operations guide](operations.md#dead-letters).

## Read side

insights-service is the query side of CQRS ([ADR 11](adr/0011-read-side-from-ledger-events.md)).
It applies each `ledger.events` event once, through an inbox, to its own tables: `accounts`,
`entries` (one row per booked movement) and `holds`. `GET /v1/transactions` pages through an
account's entries newest first, with the balance after each one, using a keyset cursor;
`GET /v1/statements?month=YYYY-MM` sums a UTC month. Both are routed by the gateway and check
ownership by relaying the customer's token to customer-service.

The read side is eventually consistent, usually within seconds of a booking.
[`reconcile.sh`](../scripts/reconcile.sh) compares every account's booked balance and active holds
with the ledger and is a CI gate.

## Fraud scoring

fraud-service scores each transfer twice and keeps the higher score
([ADR 12](adr/0012-fraud-model-onnx-hand-over.md)): fixed rules (amount bands, missing device
fingerprint) and a logistic regression trained in [`ml/fraud-model`](../ml/fraud-model) and run
with tract, a pure-Rust ONNX runtime. The model reads seven features: amount, currency, hour of
day, whether the payee is new, the customer's transfers in the last hour and the amount against
their usual amount; the last three come from a per-customer history kept in memory. Review starts
at 0.4 and decline at 0.8. Each response names its `model_version` and `rules_version`.

## Transfer saga

payment-service orchestrates a transfer ([ADR 3](adr/0003-hand-built-saga-orchestrator.md),
[ADR 9](adr/0009-synchronous-ledger-commands-and-saga-recovery.md)). Each state is saved, together
with an outbox event, before the next call; ledger commands are idempotent per transfer. If the
fraud scorer does not answer within 50 ms, small transfers go ahead flagged and large ones wait for
review ([ADR 5](adr/0005-fraud-scorer-fallback.md)). A recovery job resumes any transfer in
`INITIATED`, `SCREENING`, `RESERVING` or `SETTLING` that has not moved for 30 seconds; a
conditional update lets exactly one worker claim it.

```mermaid
stateDiagram-v2
    [*] --> INITIATED
    INITIATED --> SCREENING
    SCREENING --> RESERVING: approve
    SCREENING --> HELD_FOR_REVIEW: review
    SCREENING --> REJECTED: decline
    HELD_FOR_REVIEW --> RESERVING: analyst approves
    HELD_FOR_REVIEW --> REJECTED: analyst rejects
    RESERVING --> SETTLING: hold placed
    RESERVING --> FAILED: hold refused
    SETTLING --> COMPLETED: hold committed
    SETTLING --> FAILED: commit rejected, hold released
    COMPLETED --> [*]
    REJECTED --> [*]
    FAILED --> [*]
```

The ledger keeps double-entry journals: every journal's debits equal its credits, the available
balance is the booked balance minus active holds, and account rows are locked while a hold is
placed, so concurrent transfers cannot overdraw an account.

## Failure handling at a glance

| Failure | What happens |
| --- | --- |
| Fraud scorer slow or down | Fallback rule; large transfers held for an analyst |
| Ledger down during a transfer | Request returns the in-flight state (202); recovery finishes the transfer later |
| payment-service crashes mid-saga | Recovery resumes from the saved state; repeated ledger commands are no-ops |
| Kafka down | Transfers still complete; events wait in the outbox and are relayed when Kafka is back |
| A consumer fails on an event | Retry topic with back-off, then dead-letter topic; replay with `make replay-dlq` |
| SMTP or customer-service down | E-mail stays pending and is retried with back-off, up to five attempts |

The ledger and Kafka cases are exercised by the [chaos journeys](../tests/e2e/tests/chaos.spec.ts)
in CI.

## Observability

Every service exports traces and metrics over OTLP/HTTP to the OpenTelemetry collector in Grafana
LGTM (Compose) or to `global.otlpEndpoint` (Helm). A transfer is one trace across HTTP, gRPC and
Kafka ([ADR 13](adr/0013-one-trace-per-transfer.md)):

- **The gateway starts the trace.** A browser's `traceparent` becomes a span link, never the
  parent, and the gateway strips trace headers before proxying.
- **gRPC and HTTP calls** carry W3C `traceparent` set by each service's instrumentation.
- **Events carry the trace through the outbox.** Each outbox row stores the `traceparent` of the
  span that wrote it; Debezium copies it into a Kafka header, and notification-service and
  insights-service continue the trace from it.
- **Logs carry `trace_id` and `span_id`**, so Grafana links a log line to its trace and back.

The four SLOs, their burn-rate alerts and the two dashboards are described in
[slos.md](slos.md). Without `OTEL_EXPORTER_OTLP_ENDPOINT` a service exports nothing, so unit tests
and local runs need no collector.

## Deployment

Compose runs the whole platform for development and CI. On Kubernetes, the Helm chart in
[`deploy/helm/polyglot-bank`](../deploy/helm/polyglot-bank) runs the eight application components;
Postgres, Kafka with Kafka Connect, Valkey, Keycloak, the mail relay and the telemetry stack are
reached by address ([ADR 15](adr/0015-helm-for-the-application-tier.md)). Services keep their
Compose names, so the images run unchanged. Network policies deny everything by default and allow
exactly the calls in the table above: only the ingress controller reaches the web app, only the web
app reaches the gateway, and only payment-service reaches fraud-service.
