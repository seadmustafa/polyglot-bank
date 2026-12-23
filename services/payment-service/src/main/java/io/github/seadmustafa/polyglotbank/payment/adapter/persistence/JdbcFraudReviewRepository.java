package io.github.seadmustafa.polyglotbank.payment.adapter.persistence;

import io.github.seadmustafa.polyglotbank.payment.domain.FraudReview;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudReviewRepository;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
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

/** Reviews in {@code fraud_reviews}; reason codes are stored comma-separated. */
@Repository
class JdbcFraudReviewRepository implements FraudReviewRepository {

  private static final String SELECT =
      "SELECT r.*, t.amount, t.currency FROM fraud_reviews r JOIN transfers t ON t.id = r.transfer_id ";

  private final JdbcClient jdbc;

  JdbcFraudReviewRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void open(
      UUID transferId, double score, List<String> reasonCodes, String modelVersion, Instant heldAt) {
    jdbc.sql(
            """
            INSERT INTO fraud_reviews (transfer_id, score, reason_codes, model_version, held_at)
            VALUES (:id, :score, :codes, :model, :now)
            """)
        .param("id", transferId)
        .param("score", score)
        .param("codes", String.join(",", reasonCodes))
        .param("model", modelVersion)
        .param("now", Timestamp.from(heldAt))
        .update();
  }

  @Override
  public Optional<FraudReview> lockByTransferId(UUID transferId) {
    return jdbc.sql(SELECT + "WHERE r.transfer_id = :id FOR UPDATE OF r")
        .param("id", transferId)
        .query(JdbcFraudReviewRepository::map)
        .optional();
  }

  @Override
  public Optional<FraudReview> findByTransferId(UUID transferId) {
    return jdbc.sql(SELECT + "WHERE r.transfer_id = :id")
        .param("id", transferId)
        .query(JdbcFraudReviewRepository::map)
        .optional();
  }

  @Override
  public void decide(UUID transferId, String decision, String note, String analyst, Instant at) {
    jdbc.sql(
            """
            UPDATE fraud_reviews
            SET decision = :decision, note = :note, decided_by = :analyst, decided_at = :now
            WHERE transfer_id = :id
            """)
        .param("decision", decision)
        .param("note", note)
        .param("analyst", analyst)
        .param("now", Timestamp.from(at))
        .param("id", transferId)
        .update();
  }

  @Override
  public List<FraudReview> pending(int limit) {
    return jdbc.sql(SELECT + "WHERE r.decision IS NULL ORDER BY r.held_at, r.transfer_id LIMIT :limit")
        .param("limit", limit)
        .query(JdbcFraudReviewRepository::map)
        .list();
  }

  private static FraudReview map(ResultSet rs, int row) throws SQLException {
    String codes = rs.getString("reason_codes");
    Timestamp decidedAt = rs.getTimestamp("decided_at");
    return new FraudReview(
        rs.getObject("transfer_id", UUID.class),
        new Money(rs.getBigDecimal("amount"), Currency.getInstance(rs.getString("currency"))),
        rs.getDouble("score"),
        codes.isEmpty() ? List.of() : List.of(codes.split(",")),
        rs.getString("model_version"),
        rs.getTimestamp("held_at").toInstant(),
        rs.getString("decision"),
        rs.getString("decided_by"),
        decidedAt == null ? null : decidedAt.toInstant());
  }
}
