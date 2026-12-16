#!/usr/bin/env sh
set -eu

CONNECT_URL="${CONNECT_URL:-http://kafka-connect:8083}"

register() {
  name="$1"
  database="$2"
  topic_prefix="$3"
  slot="$4"
  schema_topic="$5"

  curl --fail --silent --show-error \
    --request PUT \
    --header 'Content-Type: application/json' \
    --data-binary @- \
    "$CONNECT_URL/connectors/$name/config" <<JSON
{
  "connector.class": "io.debezium.connector.postgresql.PostgresConnector",
  "tasks.max": "1",
  "database.hostname": "postgres",
  "database.port": "5432",
  "database.user": "debezium",
  "database.password": "$DEBEZIUM_DB_PASSWORD",
  "database.dbname": "$database",
  "topic.prefix": "$topic_prefix",
  "plugin.name": "pgoutput",
  "slot.name": "$slot",
  "publication.name": "outbox_publication",
  "publication.autocreate.mode": "disabled",
  "snapshot.mode": "no_data",
  "table.include.list": "public.outbox",
  "schema.history.internal.kafka.bootstrap.servers": "kafka:9092",
  "schema.history.internal.kafka.topic": "$schema_topic",
  "key.converter": "org.apache.kafka.connect.storage.StringConverter",
  "value.converter": "org.apache.kafka.connect.json.JsonConverter",
  "value.converter.schemas.enable": "false",
  "tombstones.on.delete": "false",
  "transforms": "outbox",
  "transforms.outbox.type": "io.debezium.transforms.outbox.EventRouter",
  "transforms.outbox.table.field.event.id": "id",
  "transforms.outbox.table.field.event.key": "aggregateid",
  "transforms.outbox.table.field.event.type": "type",
  "transforms.outbox.table.field.event.payload": "payload",
  "transforms.outbox.table.fields.additional.placement": "type:header:eventType,occurred_at:header:occurredAt,traceparent:header:traceparent",
  "transforms.outbox.route.topic.replacement": "\${routedByValue}.events",
  "transforms.outbox.table.expand.json.payload": "true"
}
JSON
}

: "${DEBEZIUM_DB_PASSWORD:?DEBEZIUM_DB_PASSWORD is required}"

register polyglot-customer-outbox customer_db polyglot-customer customer_outbox_slot schema-history.customer
register polyglot-ledger-outbox ledger_db polyglot-ledger ledger_outbox_slot schema-history.ledger
register polyglot-payment-outbox payment_db polyglot-payment payment_outbox_slot schema-history.payment
