#!/usr/bin/env bash
# Creates the platform topics with their retry and dead-letter companions, and the ACLs that give
# each client user only what it needs (ADR 19). Idempotent. Runs as the admin user.
set -euo pipefail

BOOTSTRAP="${BOOTSTRAP_SERVERS:-kafka:9092}"
PARTITIONS="${TOPIC_PARTITIONS:-6}"
REPLICATION="${TOPIC_REPLICATION:-1}"
KT=/opt/kafka/bin/kafka-topics.sh
ACL=/opt/kafka/bin/kafka-acls.sh

: "${KAFKA_ADMIN_PASSWORD:?run make env}"
CONFIG=$(mktemp)
trap 'rm -f "$CONFIG"' EXIT
chmod 600 "$CONFIG"
cat > "$CONFIG" <<PROPS
security.protocol=SASL_SSL
sasl.mechanism=PLAIN
sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="admin" password="${KAFKA_ADMIN_PASSWORD}";
ssl.truststore.type=PEM
ssl.truststore.location=${KAFKA_CA_FILE:-/certs/ca.crt}
PROPS

for topic in customer.events ledger.commands ledger.events payment.events fraud.decisions; do
  for name in "$topic" "$topic.retry" "$topic.dlq"; do
    retention=604800000            # 7 days
    [[ "$name" == *.dlq ]] && retention=2419200000   # 28 days: time to investigate and replay
    "$KT" --bootstrap-server "$BOOTSTRAP" --command-config "$CONFIG" --create --if-not-exists \
      --topic "$name" --partitions "$PARTITIONS" --replication-factor "$REPLICATION" \
      --config retention.ms="$retention" --config min.insync.replicas=1
  done
done
"$KT" --bootstrap-server "$BOOTSTRAP" --command-config "$CONFIG" --list

# allow USER ARGS...: one ACL grant; adding an ACL that exists is a no-op.
allow() {
  local user="$1"
  shift
  "$ACL" --bootstrap-server "$BOOTSTRAP" --command-config "$CONFIG" --add \
    --allow-principal "User:$user" "$@" >/dev/null
}

# Kafka Connect (Debezium): its own internal topics and group, and the event topics it fills.
allow connect --operation All --topic _connect- --resource-pattern-type prefixed
allow connect --operation All --group polyglot-bank-connect
allow connect --operation Describe --cluster
for topic in customer.events ledger.events payment.events; do
  allow connect --operation Write --operation Describe --topic "$topic"
done

# Schema Registry: its schemas topic and group.
allow schema-registry --operation All --topic _schemas
allow schema-registry --operation All --group schema-registry --resource-pattern-type prefixed
allow schema-registry --operation Describe --operation DescribeConfigs --cluster

# notification-service: reads customer and payment events, owns their retry and dead-letter copies.
for topic in customer.events payment.events; do
  allow notification-service --operation Read --operation Describe --topic "$topic"
  allow notification-service --operation Read --operation Write --operation Describe --topic "$topic.retry"
  allow notification-service --operation Read --operation Write --operation Describe --topic "$topic.dlq"
done
allow notification-service --operation Read --operation Describe --group notification- --resource-pattern-type prefixed

# insights-service: reads ledger events, owns their retry and dead-letter copies.
allow insights-service --operation Read --operation Describe --topic ledger.events
allow insights-service --operation Read --operation Write --operation Describe --topic ledger.events.retry
allow insights-service --operation Read --operation Write --operation Describe --topic ledger.events.dlq
allow insights-service --operation Read --operation Describe --group insights-service --resource-pattern-type prefixed

echo "ACLs ready"
