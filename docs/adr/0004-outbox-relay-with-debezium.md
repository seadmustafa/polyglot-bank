# 4. Relay the outbox with Debezium CDC

- Status: Accepted
- Date: 2026-12-11

## Context

Services must change state and publish an event atomically. Writing to the database and to Kafka
separately is a dual write that can lose or invent events.

## Decision

Each publishing service writes events to an `outbox` table in the same transaction as the state
change. Debezium reads committed rows from the PostgreSQL write-ahead log and publishes them with
the outbox event router. A polling publisher remains available behind a flag for environments that
cannot run Kafka Connect.

## Consequences

No polling load on the databases and only committed events are published. The platform gains a
Kafka Connect cluster to operate, and a logical replication slot per database to monitor.
