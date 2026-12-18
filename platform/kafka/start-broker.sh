#!/usr/bin/env bash
# Starts the broker after writing the admin client configuration that the healthcheck and the
# operator scripts (check-dead-letters.sh, the CI checks) pass to Kafka's command-line tools.
# It holds the admin password, so it lives in /tmp inside this container only.
set -euo pipefail

: "${KAFKA_ADMIN_PASSWORD:?run make env}"
umask 077
cat > /tmp/admin.properties <<PROPS
security.protocol=SASL_SSL
sasl.mechanism=PLAIN
sasl.jaas.config=org.apache.kafka.common.security.plain.PlainLoginModule required username="admin" password="${KAFKA_ADMIN_PASSWORD}";
ssl.truststore.type=PEM
ssl.truststore.location=/certs/ca.crt
PROPS
exec /etc/kafka/docker/run
