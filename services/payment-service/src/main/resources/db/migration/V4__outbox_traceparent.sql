-- The W3C traceparent of the span that wrote each event (ADR 0013). The outbox relay copies it
-- into the Kafka record's traceparent header, so consumers continue the producer's trace.
-- Nullable: events written outside a trace, and every row written before this column, have none.
ALTER TABLE outbox ADD COLUMN traceparent VARCHAR(55);
