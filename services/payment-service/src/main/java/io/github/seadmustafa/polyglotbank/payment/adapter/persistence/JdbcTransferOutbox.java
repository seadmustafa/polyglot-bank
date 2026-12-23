package io.github.seadmustafa.polyglotbank.payment.adapter.persistence;

import io.github.seadmustafa.polyglotbank.payment.domain.TransferEvent;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferOutbox;
import io.github.seadmustafa.polyglotbank.payment.observability.TraceContextCarrier;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Writes events to the outbox; refuses to run outside the caller's transaction. */
@Repository
class JdbcTransferOutbox implements TransferOutbox {

  private final JdbcClient jdbc;
  private final JsonMapper json;
  private final TraceContextCarrier trace;

  JdbcTransferOutbox(JdbcClient jdbc, JsonMapper json, TraceContextCarrier trace) {
    this.jdbc = jdbc;
    this.json = json;
    this.trace = trace;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void append(TransferEvent event) {
    jdbc.sql(
            """
            INSERT INTO outbox
                (id, aggregatetype, aggregateid, type, payload, occurred_at, traceparent)
            VALUES (:id, 'payment', :transfer, :type, CAST(:payload AS JSONB), :now, :traceparent)
            """)
        .param("id", UUID.randomUUID())
        .param("transfer", event.transferId().toString())
        .param("type", event.getClass().getSimpleName())
        .param("payload", json.writeValueAsString(payloadOf(event)))
        .param("now", Timestamp.from(event.occurredAt()))
        .param("traceparent", trace.traceparent())
        .update();
  }

  private static Map<String, Object> payloadOf(TransferEvent event) {
    return switch (event) {
      case TransferEvent.TransferInitiated e ->
          Map.of(
              "transferId", e.transferId().toString(),
              "customerId", e.customerId().toString(),
              "sourceAccountId", e.sourceAccountId().toString(),
              "destinationIban", e.destinationIban(),
              "amount",
                  Map.of(
                      "amount", e.amount().amount().toPlainString(),
                      "currency", e.amount().currency().getCurrencyCode()));
      case TransferEvent.TransferStateChanged e ->
          e.failureReason() == null
              ? Map.of("state", e.state().name())
              : Map.of("state", e.state().name(), "failureReason", e.failureReason());
    };
  }
}
