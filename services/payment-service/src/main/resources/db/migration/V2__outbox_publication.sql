-- Logical-replication publication for the outbox relay (Debezium, ADR 0004).
-- Created here, by the table owner, because PostgreSQL only lets a table's owner add it to a
-- publication; the debezium role only reads the table and owns the replication slot.
CREATE PUBLICATION outbox_publication FOR TABLE outbox;
