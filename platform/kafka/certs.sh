#!/usr/bin/env bash
# Creates the local certificate authority and the Kafka broker's certificate (Docker Compose only).
# Idempotent: an existing CA and keystore are kept, so clients that trust the CA keep working.
#
# Output, in /certs (a volume):
#   ca.crt     the CA certificate (PEM); every Kafka client trusts it
#   kafka.p12  the broker's key and certificate chain (PKCS12, password KAFKA_KEYSTORE_PASSWORD),
#              valid for the names kafka and localhost
# The CA's own key stays in ca.p12, which only this script reads.
set -euo pipefail

: "${KAFKA_KEYSTORE_PASSWORD:?run make env}"
cd /certs
pass="$KAFKA_KEYSTORE_PASSWORD"

if [[ ! -f ca.p12 ]]; then
  keytool -genkeypair -alias ca -dname "CN=Polyglot Bank local CA" -keyalg EC -groupname secp256r1 \
    -validity 3650 -ext bc:c -ext KeyUsage=keyCertSign,cRLSign \
    -keystore ca.p12 -storetype PKCS12 -storepass "$pass"
fi
keytool -exportcert -rfc -alias ca -keystore ca.p12 -storepass "$pass" > ca.crt

if [[ ! -f kafka.p12 ]]; then
  keytool -genkeypair -alias kafka -dname "CN=kafka" -keyalg EC -groupname secp256r1 -validity 825 \
    -keystore kafka.p12 -storetype PKCS12 -storepass "$pass"
  keytool -certreq -alias kafka -keystore kafka.p12 -storepass "$pass" \
    | keytool -gencert -alias ca -keystore ca.p12 -storepass "$pass" -rfc -validity 825 \
        -ext SAN=dns:kafka,dns:localhost -ext KeyUsage=digitalSignature -ext ExtendedKeyUsage=serverAuth,clientAuth \
    > kafka.crt
  keytool -importcert -noprompt -alias ca -file ca.crt -keystore kafka.p12 -storepass "$pass"
  keytool -importcert -alias kafka -file kafka.crt -keystore kafka.p12 -storepass "$pass"
  rm -f kafka.crt
fi

# Readable by the broker and clients, which run as other users; the keystore is password
# protected and the CA key never leaves ca.p12.
chmod 644 ca.crt kafka.p12
chmod 600 ca.p12
echo "kafka certificates ready"
