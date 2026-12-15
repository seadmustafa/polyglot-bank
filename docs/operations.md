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
