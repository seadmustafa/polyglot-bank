#!/usr/bin/env bash
# Creates one database and one least-privilege owner role per service.
# Runs once, on the first start of an empty data volume.
set -euo pipefail

create() {
  local db="$1" role="$2" password="$3"
  if [[ -z "$password" ]]; then
    echo "missing password for role $role" >&2
    exit 1
  fi
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
    -v role="$role" -v db="$db" -v password="$password" <<'SQL'
CREATE ROLE :"role" LOGIN PASSWORD :'password' NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE DATABASE :"db" OWNER :"role";
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
SQL
}

grant_debezium() {
  local db="$1" owner="$2"
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$db" \
    -v owner="$owner" -v db="$db" <<'SQL'
GRANT CONNECT, CREATE ON DATABASE :"db" TO debezium;
GRANT USAGE ON SCHEMA public TO debezium;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO debezium;
ALTER DEFAULT PRIVILEGES FOR ROLE :"owner" IN SCHEMA public
  GRANT SELECT ON TABLES TO debezium;
SQL
}

create customer_db     customer_svc     "${CUSTOMER_DB_PASSWORD:-}"
create ledger_db       ledger_svc       "${LEDGER_DB_PASSWORD:-}"
create payment_db      payment_svc      "${PAYMENT_DB_PASSWORD:-}"
create fraud_db        fraud_svc        "${FRAUD_DB_PASSWORD:-}"
create insights_db     insights_svc     "${INSIGHTS_DB_PASSWORD:-}"
create notification_db notification_svc "${NOTIFICATION_DB_PASSWORD:-}"
create keycloak_db     keycloak_svc     "${KEYCLOAK_DB_PASSWORD:-}"

# Debezium reads the outbox tables of the services that publish events (Phase 3).
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  -v password="${DEBEZIUM_DB_PASSWORD:?DEBEZIUM_DB_PASSWORD is required}" <<'SQL'
CREATE ROLE debezium LOGIN REPLICATION PASSWORD :'password';
SQL

grant_debezium customer_db customer_svc
grant_debezium ledger_db ledger_svc
grant_debezium payment_db payment_svc
