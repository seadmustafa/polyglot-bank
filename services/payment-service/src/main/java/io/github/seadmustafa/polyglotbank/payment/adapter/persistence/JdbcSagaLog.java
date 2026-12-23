package io.github.seadmustafa.polyglotbank.payment.adapter.persistence;

import io.github.seadmustafa.polyglotbank.payment.domain.SagaLog;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** Completed saga steps in {@code saga_steps}, with their detail as JSON. */
@Repository
class JdbcSagaLog implements SagaLog {

  private final JdbcClient jdbc;
  private final JsonMapper json;

  JdbcSagaLog(JdbcClient jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  @Override
  public void record(UUID transferId, TransferState step, Map<String, Object> detail, Instant at) {
    jdbc.sql(
            """
            INSERT INTO saga_steps (id, transfer_id, step_name, status, detail, started_at, completed_at)
            VALUES (:id, :transfer, :name, 'COMPLETED', CAST(:detail AS JSONB), :now, :now)
            """)
        .param("id", UUID.randomUUID())
        .param("transfer", transferId)
        .param("name", step.name())
        .param("detail", json.writeValueAsString(detail))
        .param("now", Timestamp.from(at))
        .update();
  }
}
