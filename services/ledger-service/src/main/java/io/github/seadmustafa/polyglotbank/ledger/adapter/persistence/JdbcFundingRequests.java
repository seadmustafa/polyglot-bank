package io.github.seadmustafa.polyglotbank.ledger.adapter.persistence;

import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.FundingRequests;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Deposit idempotency keys in {@code funding_requests}. */
@Repository
class JdbcFundingRequests implements FundingRequests {

  private final JdbcClient jdbc;

  JdbcFundingRequests(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Entry> find(String ownerSubject, String key) {
    return jdbc.sql(
            """
            SELECT request_hash, booked_balance, available_balance FROM funding_requests
            WHERE owner_subject = :owner AND idem_key = :key
            """)
        .param("owner", ownerSubject)
        .param("key", key)
        .query(
            (rs, row) ->
                new Entry(
                    rs.getString("request_hash"),
                    rs.getBigDecimal("booked_balance"),
                    rs.getBigDecimal("available_balance")))
        .optional();
  }

  @Override
  public boolean saveIfAbsent(
      String ownerSubject, String key, String requestHash, UUID journalId, Instant at) {
    return jdbc.sql(
                """
                INSERT INTO funding_requests
                  (owner_subject, idem_key, request_hash, journal_id, booked_balance,
                   available_balance, created_at)
                VALUES (:owner, :key, :hash, :journal, 0, 0, :now)
                ON CONFLICT (owner_subject, idem_key) DO NOTHING
                """)
            .param("owner", ownerSubject)
            .param("key", key)
            .param("hash", requestHash)
            .param("journal", journalId)
            .param("now", Timestamp.from(at))
            .update()
        == 1;
  }

  @Override
  public void recordBalances(String ownerSubject, String key, Balances balances) {
    jdbc.sql(
            """
            UPDATE funding_requests
            SET booked_balance = :booked, available_balance = :available
            WHERE owner_subject = :owner AND idem_key = :key
            """)
        .param("booked", balances.booked().amount())
        .param("available", balances.available().amount())
        .param("owner", ownerSubject)
        .param("key", key)
        .update();
  }
}
