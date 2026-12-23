package io.github.seadmustafa.polyglotbank.payment.adapter.persistence;

import io.github.seadmustafa.polyglotbank.payment.domain.InFlightTransfer;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferRepository;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Transfers in {@code transfers}, their keys in {@code idempotency_keys}. */
@Repository
class JdbcTransferRepository implements TransferRepository {

  private static final String IN_FLIGHT = "('INITIATED', 'SCREENING', 'RESERVING', 'SETTLING')";

  private final JdbcClient jdbc;

  JdbcTransferRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<KeyedTransfer> findByIdempotencyKey(String ownerSubject, String key) {
    return jdbc.sql(
            """
            SELECT t.*, k.request_hash
            FROM idempotency_keys k JOIN transfers t ON t.id = k.transfer_id
            WHERE k.owner_subject = :owner AND k.idem_key = :key
            """)
        .param("owner", ownerSubject)
        .param("key", key)
        .query((rs, row) -> new KeyedTransfer(rs.getString("request_hash"), map(rs, row)))
        .optional();
  }

  @Override
  public boolean saveIdempotencyKey(
      String ownerSubject, String key, String requestHash, UUID transferId, Instant at) {
    return jdbc.sql(
                """
                INSERT INTO idempotency_keys
                  (owner_subject, idem_key, request_hash, transfer_id, created_at)
                VALUES (:owner, :key, :hash, :id, :now)
                ON CONFLICT (owner_subject, idem_key) DO NOTHING
                """)
            .param("owner", ownerSubject)
            .param("key", key)
            .param("hash", requestHash)
            .param("id", transferId)
            .param("now", Timestamp.from(at))
            .update()
        == 1;
  }

  @Override
  public void insert(Transfer t) {
    jdbc.sql(
            """
            INSERT INTO transfers
              (id, owner_subject, customer_id, source_account_id, destination_iban, amount,
               currency, reference, state, created_at, updated_at)
            VALUES
              (:id, :owner, :customer, :source, :destination, :amount, :currency,
               :reference, :state, :created, :updated)
            """)
        .param("id", t.transferId())
        .param("owner", t.ownerSubject())
        .param("customer", t.customerId())
        .param("source", t.sourceAccountId())
        .param("destination", t.destinationIban())
        .param("amount", t.amount().amount())
        .param("currency", t.amount().currency().getCurrencyCode())
        .param("reference", t.reference())
        .param("state", t.state().name())
        .param("created", Timestamp.from(t.createdAt()))
        .param("updated", Timestamp.from(t.updatedAt()))
        .update();
  }

  @Override
  public Optional<Transfer> findById(UUID transferId) {
    return jdbc.sql("SELECT * FROM transfers WHERE id = :id")
        .param("id", transferId)
        .query(JdbcTransferRepository::map)
        .optional();
  }

  @Override
  public Optional<Transfer> lockById(UUID transferId) {
    return jdbc.sql("SELECT * FROM transfers WHERE id = :id FOR UPDATE")
        .param("id", transferId)
        .query(JdbcTransferRepository::map)
        .optional();
  }

  @Override
  public Optional<Transfer> findByIdAndOwner(UUID transferId, String ownerSubject) {
    return jdbc.sql("SELECT * FROM transfers WHERE id = :id AND owner_subject = :owner")
        .param("id", transferId)
        .param("owner", ownerSubject)
        .query(JdbcTransferRepository::map)
        .optional();
  }

  @Override
  public List<Transfer> listByOwner(String ownerSubject, int limit) {
    return jdbc.sql(
            """
            SELECT * FROM transfers
            WHERE owner_subject = :owner
            ORDER BY created_at DESC, id DESC
            LIMIT :limit
            """)
        .param("owner", ownerSubject)
        .param("limit", limit)
        .query(JdbcTransferRepository::map)
        .list();
  }

  @Override
  public void updateState(
      UUID transferId,
      TransferState state,
      String failureReason,
      Double fraudScore,
      boolean fraudFallback,
      Instant at) {
    jdbc.sql(
            """
            UPDATE transfers
            SET state = :state, failure_reason = :reason, fraud_score = COALESCE(:score, fraud_score),
                fraud_fallback = fraud_fallback OR :fallback, updated_at = :now
            WHERE id = :id
            """)
        .param("state", state.name())
        .param("reason", failureReason)
        .param("score", fraudScore)
        .param("fallback", fraudFallback)
        .param("now", Timestamp.from(at))
        .param("id", transferId)
        .update();
  }

  @Override
  public List<InFlightTransfer> staleInFlight(Instant cutoff, int limit) {
    return jdbc.sql(
            "SELECT id, updated_at FROM transfers WHERE state IN "
                + IN_FLIGHT
                + " AND updated_at < :cutoff ORDER BY updated_at LIMIT :limit")
        .param("cutoff", Timestamp.from(cutoff))
        .param("limit", limit)
        .query(
            (rs, row) ->
                new InFlightTransfer(
                    rs.getObject("id", UUID.class), rs.getTimestamp("updated_at").toInstant()))
        .list();
  }

  @Override
  public boolean claim(InFlightTransfer transfer, Instant now) {
    return jdbc.sql(
                "UPDATE transfers SET updated_at = :now"
                    + " WHERE id = :id AND updated_at = :seen AND state IN "
                    + IN_FLIGHT)
            .param("now", Timestamp.from(now))
            .param("id", transfer.transferId())
            .param("seen", Timestamp.from(transfer.updatedAt()))
            .update()
        == 1;
  }

  private static Transfer map(ResultSet rs, int row) throws SQLException {
    Currency currency = Currency.getInstance(rs.getString("currency"));
    return new Transfer(
        rs.getObject("id", UUID.class),
        rs.getString("owner_subject"),
        rs.getObject("customer_id", UUID.class),
        rs.getObject("source_account_id", UUID.class),
        rs.getString("destination_iban"),
        new Money(rs.getBigDecimal("amount"), currency),
        rs.getString("reference"),
        TransferState.valueOf(rs.getString("state")),
        rs.getString("failure_reason"),
        rs.getObject("fraud_score", Double.class),
        rs.getBoolean("fraud_fallback"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant(),
        false);
  }
}
