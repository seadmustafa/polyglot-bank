package io.github.seadmustafa.polyglotbank.ledger.adapter.persistence;

import io.github.seadmustafa.polyglotbank.ledger.domain.IdempotencyStore;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class JdbcIdempotencyStore implements IdempotencyStore {

  private final JdbcClient jdbc;

  JdbcIdempotencyStore(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Entry> find(String ownerSubject, String key) {
    return jdbc.sql(
            "SELECT request_hash, account_id FROM idempotency_keys WHERE owner_subject = :owner AND idem_key = :key")
        .param("owner", ownerSubject)
        .param("key", key)
        .query((rs, row) -> new Entry(rs.getString("request_hash"), rs.getObject("account_id", UUID.class)))
        .optional();
  }

  @Override
  public boolean saveIfAbsent(String ownerSubject, String key, String requestHash, UUID accountId) {
    return jdbc.sql(
                """
                INSERT INTO idempotency_keys (owner_subject, idem_key, request_hash, account_id, created_at)
                VALUES (:owner, :key, :hash, :accountId, :now)
                ON CONFLICT (owner_subject, idem_key) DO NOTHING
                """)
            .param("owner", ownerSubject)
            .param("key", key)
            .param("hash", requestHash)
            .param("accountId", accountId)
            .param("now", Timestamp.from(Instant.now()))
            .update()
        == 1;
  }
}
