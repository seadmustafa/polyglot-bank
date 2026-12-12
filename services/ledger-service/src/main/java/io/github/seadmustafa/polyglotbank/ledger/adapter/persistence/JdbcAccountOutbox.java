package io.github.seadmustafa.polyglotbank.ledger.adapter.persistence;

import io.github.seadmustafa.polyglotbank.ledger.domain.AccountEvent;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountOutbox;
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
class JdbcAccountOutbox implements AccountOutbox {

  private final JdbcClient jdbc;
  private final JsonMapper json;

  JdbcAccountOutbox(JdbcClient jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  @Override
  @Transactional(propagation = Propagation.MANDATORY)
  public void append(AccountEvent event) {
    jdbc.sql(
            """
            INSERT INTO outbox (id, aggregatetype, aggregateid, type, payload, occurred_at)
            VALUES (:id, 'account', :aggregateId, :type, CAST(:payload AS JSONB), :occurredAt)
            """)
        .param("id", UUID.randomUUID())
        .param("aggregateId", event.accountId().toString())
        .param("type", event.getClass().getSimpleName())
        .param("payload", json.writeValueAsString(payloadOf(event)))
        .param("occurredAt", Timestamp.from(event.occurredAt()))
        .update();
  }

  private static Map<String, Object> payloadOf(AccountEvent event) {
    return switch (event) {
      case AccountEvent.AccountOpened e ->
          Map.of(
              "accountId", e.accountId(),
              "customerId", e.customerId(),
              "iban", e.iban(),
              "currency", e.currency());
    };
  }
}
