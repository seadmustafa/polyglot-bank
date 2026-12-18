# Operations guide

How to run, check and repair the local platform. Everything binds to `127.0.0.1`.

## Start and stop

```bash
make env       # write .env with random secrets; re-run after pulling to add new ones
make up-all    # infrastructure, topics and schemas, every service, then outbox connectors and Vault key
make down      # stop, keep data
make clean     # stop and delete every volume (needed after realm changes: Keycloak imports it once)
make help      # every target
```

After pulling changes that add a Keycloak client or a secret (as Phase 3 did), run
`make env && make clean && make up-all`.

## Addresses

| URL | What |
| --- | --- |
| <http://localhost:5173> | Web app (through nginx and the gateway) |
| <http://localhost:8080/health/ready> | Gateway readiness |
| <http://localhost:8180> | Keycloak (admin user `admin`, password `KEYCLOAK_ADMIN_PASSWORD` in `.env`) |
| <http://localhost:8025> | Mailpit: every e-mail the bank sends |
| <http://localhost:3000> | Grafana (LGTM) |
| <http://localhost:8092/connectors> | Kafka Connect REST API (outbox connectors) |
| <http://localhost:8200> | Vault (dev mode) |

Service ports: customer 8081, payment 8082, ledger 8083, fraud 8084 (gRPC 9090), insights 8085,
notification 8086.

## Health checks

```bash
curl -s localhost:8083/actuator/health/readiness       # a JVM service
curl -s localhost:8086/health/ready                    # a Go service
curl -s localhost:8092/connectors/polyglot-payment-outbox/status   # connector and task RUNNING?
```

If a connector task is `FAILED`, its `trace` field says why; restart it with
`curl -X POST 'localhost:8092/connectors/<name>/restart?includeTasks=true'`. Events are not lost
while it is down: the replication slot keeps them until the connector reads them.

## Watching events

```bash
docker compose --env-file .env -f platform/compose/compose.yaml exec kafka \
  /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
  --topic payment.events --from-beginning --property print.headers=true
```

## Dead letters

notification-service retries a failing event three times (after 2 s, 10 s and 50 s) on
`<topic>.retry`, then moves it to `<topic>.dlq` with the error in the `x-error` header. Malformed
events go to the DLQ at once ([ADR 10](adr/0010-notifications-from-events.md)).

1. Read the dead letters and their `x-error` header (command above, topic `payment.events.dlq`).
2. Fix the cause (a bug, missing data, a service that was down).
3. Replay: `make replay-dlq TOPIC=payment.events`. Each dead letter is sent back to its topic once;
   the consumer's inbox ignores events it already applied, so replaying is safe.

insights-service handles `ledger.events` the same way, with its own `ledger.events.retry` and
`ledger.events.dlq` ([ADR 11](adr/0011-read-side-from-ledger-events.md)).
`make replay-dlq TOPIC=ledger.events` sends its dead letters to `ledger.events.retry`, which only
the read side consumes, so a replay never reaches another consumer of the ledger's events.

## Read side

History and statements come from insights-service's own database, a few seconds behind the
ledger. To check that it agrees with the ledger:

```bash
make reconcile   # needs a running stack; RECONCILE_TIMEOUT=90 by default
```

It compares, for every account, the booked balance and the sum of active holds in `ledger_db` and
`insights_db`, waits up to the timeout for the read side to catch up, and prints the accounts that
still differ. A difference that lasts usually means an event is in `ledger.events.dlq`: read it,
fix the cause and replay it. The read side can be rebuilt by stopping insights-service, emptying
`insights_db` and resetting its consumer group to the start of `ledger.events`, as long as Kafka
still holds every event (seven days).

## Fraud model

fraud-service logs `fraud model loaded` with the model version at start-up and reports it at
`GET localhost:8084/info` and on every decision. It will not start with a model whose checksum
does not match its metadata. To retrain and check a new model:

```bash
make train-fraud-model   # train on synthetic data, apply the quality gate, write the model
```

Then review the metrics in `services/fraud-service/models/fraud-v1.json` and open a pull request;
fraud-service's tests check the golden vectors ([ADR 12](adr/0012-fraud-model-onnx-hand-over.md)).
If the model cannot score a transfer, the rules decide alone and the decision says
`rules-only-1`.

## Stuck transfers

payment-service resumes transfers that have not moved for 30 seconds every 15 seconds. To see
what is in flight:

```bash
docker compose --env-file .env -f platform/compose/compose.yaml exec postgres \
  psql -U postgres -d payment_db -c \
  "SELECT id, state, updated_at FROM transfers WHERE state IN ('INITIATED','SCREENING','RESERVING','SETTLING')"
```

A transfer that stays there means a dependency is still down; the payment-service log names it.
Held transfers (`HELD_FOR_REVIEW`) wait for an analyst: give a user the realm role `analyst` in
Keycloak, then use `GET /v1/fraud/reviews` and `POST /v1/fraud/reviews/{id}/decision`.

## E-mail

Undelivered e-mails stay `PENDING` in `notification_db.notifications` and are retried with
back-off; after five attempts they are marked `FAILED` with the reason in `email_error`.

## Chaos checks

```bash
make chaos     # needs a running stack (make up-all)
```

Stops the ledger in the middle of a transfer (the saga pauses and recovery finishes it once; both
balances are checked), and stops Kafka during a transfer (the payment completes and its
notification arrives once Kafka is back). CI runs the same journeys on every pull request.

## Traces and dashboards

Grafana at <http://localhost:3000> (Compose) has the **Polyglot Bank / SLOs** and **Polyglot Bank /
Services** dashboards. To follow one transfer, take the `trace_id` from any service's log line, or
search Tempo in Explore:

```text
{ resource.service.name = "payment-service" && name =~ "POST /v1/transfers.*" }
```

A transfer's trace runs from the gateway through payment, fraud and ledger, then on through Kafka to
notification-service and insights-service ([ADR 13](adr/0013-one-trace-per-transfer.md)).
`make check-traces` checks that such a trace exists.

## When an SLO alert fires

The alerts and their thresholds are in [slos.md](slos.md#alerts). Every alert names its SLO.

1. **Open the SLOs dashboard** and find the SLO's burn rate. A page means the month's budget goes
   in days at this rate; a ticket means weeks.
2. **Find where the errors or the slow requests are.** On the Services dashboard, compare requests,
   errors and p99 per service and the calls between services. For latency, sort traces in Tempo by
   duration and open the slowest; the widest span is usually the cause.
3. **By SLO:**
   - `api-availability`: look for 5xx by route on the gateway panel, then the service behind the
     route. A spike right after a deploy is a reason to roll back first and investigate after
     (`helm rollback` on Kubernetes).
   - `api-latency` and `transfer-latency`: check the database spans and the ledger hold calls. A
     saturated pool or lock waits on `account` rows show as long ledger spans.
   - `fraud-latency`: check fraud-service CPU and replicas. The saga falls back to review above 50 ms
     ([ADR 5](adr/0005-fraud-scorer-fallback.md)), so transfers keep flowing, but more of them wait
     for an analyst.
4. **When it is over**, note the budget spent. If one incident spent more than a fifth of the
   month's budget, write a short blameless review.

## Changing the outbox connectors

The outbox tables carry a `traceparent` column, and the connectors copy it into a Kafka header
(`register-outbox-connectors.sh`). Order matters when upgrading an existing installation:

1. Deploy the services first, so Flyway adds the column (customer V3, ledger and payment V4).
2. Then re-register the connectors. A connector that names a column the table does not have yet
   fails its task.

Events written before the upgrade have no trace header; consumers start a new trace for them.

## Running on Kubernetes

The Helm chart in [`deploy/helm/polyglot-bank`](../deploy/helm/polyglot-bank) runs the application
tier ([ADR 15](adr/0015-helm-for-the-application-tier.md)). Before installing, the cluster needs:

| Platform service | Set in values | Notes |
| --- | --- | --- |
| PostgreSQL with the databases and roles from [`init-databases.sh`](../platform/postgres/init-databases.sh) | `global.postgres` | TLS with `verify-full`; put the CA in a Secret and set `global.postgres.caFrom` |
| Kafka with a SASL_SSL listener, Kafka Connect with Debezium, Schema Registry, the topics and ACLs from [`create-topics.sh`](../platform/kafka/create-topics.sh) | `global.kafka.bootstrap`, `global.kafka.caFrom` | Register the outbox connectors after the services have migrated (see above). A user per client, as in the compose file |
| Valkey | `global.valkey.addr` | Gateway sessions |
| Keycloak with the [realm](../platform/keycloak/realm-polyglot-bank.json) | `global.oidc` | The issuer as browsers see it, and the address pods use |
| An SMTP relay | `global.smtp.addr` | |
| HashiCorp Vault with the Transit engine, key `pii` and AppRole `customer-service` (as [`init-transit.sh`](../platform/vault/init-transit.sh) sets up) | `global.vault.addr` | Encrypts customer PII; use auto-unseal, never a stored unseal key |
| An OpenTelemetry collector | `global.otlpEndpoint` | Load [`slo.rules.yaml`](../platform/observability/rules/slo.rules.yaml) into its Prometheus |
| An ingress controller and a CNI that enforces NetworkPolicy | `ingress`, `networkPolicy` | |
| Linkerd with its CNI plugin | `mesh.linkerd` | Mutual TLS between every pair of services ([ADR 20](adr/0020-service-mtls-with-a-mesh.md)); without it traffic between pods is plaintext |

Each component reads its secrets from a Secret with the component's name:

| Secret | Keys |
| --- | --- |
| `edge-gateway` | `oidc-client-secret`, `valkey-password`, `session-secret` |
| `customer-service` | `db-password`, `vault-role-id`, `vault-secret-id` (AppRole `customer-service`, ADR 18) |
| `ledger-service` | `db-password` |
| `payment-service` | `db-password`, `client-secret` (Keycloak client `pb-payment`) |
| `insights-service` | `db-password`, `kafka-password` (Kafka user `insights-service`) |
| `notification-service` | `db-password`, `client-secret` (Keycloak client `pb-notification`), `kafka-password` (Kafka user `notification-service`) |

Then install with an immutable image tag, or better, the digests the Images workflow printed:

```bash
helm upgrade --install bank deploy/helm/polyglot-bank --namespace bank --create-namespace \
  --set global.image.tag=sha-<commit> \
  --set ingress.host=bank.example.com \
  -f my-values.yaml
kubectl --namespace bank rollout status deployment --timeout 5m
```

Label the namespace `pod-security.kubernetes.io/enforce=restricted`; the chart meets that standard.
`make helm-check` lints the chart and validates its manifests locally.
