#!/usr/bin/env bash
# Creates the platform topics with their retry and dead-letter companions. Idempotent.
set -euo pipefail

BOOTSTRAP="${BOOTSTRAP_SERVERS:-kafka:9092}"
PARTITIONS="${TOPIC_PARTITIONS:-6}"
REPLICATION="${TOPIC_REPLICATION:-1}"
KT=/opt/kafka/bin/kafka-topics.sh

for topic in customer.events ledger.commands ledger.events payment.events fraud.decisions; do
  for name in "$topic" "$topic.retry" "$topic.dlq"; do
    retention=604800000            # 7 days
    [[ "$name" == *.dlq ]] && retention=2419200000   # 28 days: time to investigate and replay
    "$KT" --bootstrap-server "$BOOTSTRAP" --create --if-not-exists --topic "$name" \
      --partitions "$PARTITIONS" --replication-factor "$REPLICATION" \
      --config retention.ms="$retention" --config min.insync.replicas=1
  done
done
"$KT" --bootstrap-server "$BOOTSTRAP" --list
