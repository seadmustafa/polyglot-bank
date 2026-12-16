package io.github.seadmustafa.polyglotbank.payment.application;

import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import io.github.seadmustafa.polyglotbank.payment.observability.TraceContextCarrier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.json.JsonMapper;

/** Persists transfer and saga changes with their outbox records in one database transaction. */
@Service
public class TransferService {

  private final JdbcClient jdbc;
  private final TransactionOperations tx;
  private final Clock clock;
  private final JsonMapper json;
  private final TraceContextCarrier trace;

  public TransferService(
      JdbcClient jdbc,
      TransactionOperations tx,
      Clock clock,
      JsonMapper json,
      TraceContextCarrier trace) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.clock = clock;
    this.json = json;
    this.trace = trace;
  }

  public record Start(
      String ownerSubject,
      UUID customerId,
      UUID sourceAccountId,
      String destinationIban,
      Money amount,
      String reference,
      String idempotencyKey) {
    String requestHash() {
      return TransferService.requestHash(sourceAccountId, destinationIban, amount, reference);
    }
  }

  public record Transfer(
      UUID transferId,
      String ownerSubject,
      UUID customerId,
      UUID sourceAccountId,
      String destinationIban,
      Money amount,
      String reference,
      TransferState state,
      String failureReason,
      Double fraudScore,
      boolean fraudFallback,
      Instant createdAt,
      Instant updatedAt,
      boolean replayed) {}

  public Transfer start(Start command) {
    Optional<Transfer> existing = replay(command);
    if (existing.isPresent()) {
      return existing.get();
    }
    try {
      return tx.execute(
          status -> {
            UUID id = UUID.randomUUID();
            Instant now = clock.instant();
            int inserted =
                jdbc.sql(
                        """
                        INSERT INTO idempotency_keys
                          (owner_subject, idem_key, request_hash, transfer_id, created_at)
                        VALUES (:owner, :key, :hash, :id, :now)
                        ON CONFLICT (owner_subject, idem_key) DO NOTHING
                        """)
                    .param("owner", command.ownerSubject())
                    .param("key", command.idempotencyKey())
                    .param("hash", command.requestHash())
                    .param("id", id)
                    .param("now", Timestamp.from(now))
                    .update();
            if (inserted == 0) {
              throw new DuplicateTransferException();
            }

            jdbc.sql(
                    """
                    INSERT INTO transfers
                      (id, owner_subject, customer_id, source_account_id, destination_iban, amount,
                       currency, reference, state, created_at, updated_at)
                    VALUES
                      (:id, :owner, :customer, :source, :destination, :amount, :currency,
                       :reference, 'INITIATED', :now, :now)
                    """)
                .param("id", id)
                .param("owner", command.ownerSubject())
                .param("customer", command.customerId())
                .param("source", command.sourceAccountId())
                .param("destination", command.destinationIban())
                .param("amount", command.amount().amount())
                .param("currency", command.amount().currency().getCurrencyCode())
                .param("reference", command.reference())
                .param("now", Timestamp.from(now))
                .update();
            appendStep(id, TransferState.INITIATED, "COMPLETED", Map.of(), now);
            appendEvent("TransferInitiated", id, now, command);
            return new Transfer(
                id,
                command.ownerSubject(),
                command.customerId(),
                command.sourceAccountId(),
                command.destinationIban(),
                command.amount(),
                command.reference(),
                TransferState.INITIATED,
                null,
                null,
                false,
                now,
                now,
                false);
          });
    } catch (DuplicateTransferException e) {
      return replay(command)
          .orElseThrow(() -> new IllegalStateException("transfer idempotency key vanished", e));
    }
  }

  public Transfer transition(
      UUID transferId,
      TransferState next,
      String failureReason,
      Double fraudScore,
      boolean fallback,
      Map<String, Object> detail) {
    return tx.execute(
        status -> applyTransition(transferId, next, failureReason, fraudScore, fallback, detail));
  }

  /** Holds a transfer for an analyst and opens its review, in one transaction. */
  public Transfer holdForReview(
      UUID transferId,
      double score,
      List<String> reasonCodes,
      String modelVersion,
      boolean fallback,
      Map<String, Object> detail) {
    return tx.execute(
        status -> {
          Transfer held =
              applyTransition(transferId, TransferState.HELD_FOR_REVIEW, null, score, fallback, detail);
          jdbc.sql(
                  """
                  INSERT INTO fraud_reviews (transfer_id, score, reason_codes, model_version, held_at)
                  VALUES (:id, :score, :codes, :model, :now)
                  """)
              .param("id", transferId)
              .param("score", Math.clamp(score, 0.0, 1.0))
              .param("codes", String.join(",", reasonCodes))
              .param("model", modelVersion == null || modelVersion.isBlank() ? null : modelVersion)
              .param("now", Timestamp.from(held.updatedAt()))
              .update();
          return held;
        });
  }

  /** An analyst's verdict on a held transfer: approve resumes the saga, reject ends it. */
  public Review decideReview(UUID transferId, boolean approve, String note, String analyst) {
    return tx.execute(
        status -> {
          Review review =
              reviews("WHERE r.transfer_id = :id FOR UPDATE OF r", 1, transferId).stream()
                  .findFirst()
                  .orElseThrow(TransferNotFoundException::new);
          if (review.decision() != null) {
            throw new InvalidTransferTransitionException(TransferState.HELD_FOR_REVIEW, TransferState.HELD_FOR_REVIEW);
          }
          Instant now = clock.instant();
          jdbc.sql(
                  """
                  UPDATE fraud_reviews
                  SET decision = :decision, note = :note, decided_by = :analyst, decided_at = :now
                  WHERE transfer_id = :id
                  """)
              .param("decision", approve ? "APPROVE" : "REJECT")
              .param("note", note)
              .param("analyst", analyst)
              .param("now", Timestamp.from(now))
              .param("id", transferId)
              .update();
          applyTransition(
              transferId,
              approve ? TransferState.RESERVING : TransferState.REJECTED,
              approve ? null : "REVIEW_REJECTED",
              null,
              false,
              Map.of("decision", approve ? "APPROVE" : "REJECT", "analyst", analyst, "note", note));
          return reviews("WHERE r.transfer_id = :id", 1, transferId).getFirst();
        });
  }

  /** Reviews waiting for a decision, oldest first. */
  public List<Review> pendingReviews(int limit) {
    return reviews("WHERE r.decision IS NULL ORDER BY r.held_at, r.transfer_id LIMIT :limit", limit, null);
  }

  /** In-flight transfers that have not moved for {@code olderThan}, oldest first. */
  public List<InFlight> staleInFlight(Duration olderThan, int limit) {
    return jdbc.sql(
            """
            SELECT id, updated_at FROM transfers
            WHERE state IN ('INITIATED', 'SCREENING', 'RESERVING', 'SETTLING')
              AND updated_at < :cutoff
            ORDER BY updated_at
            LIMIT :limit
            """)
        .param("cutoff", Timestamp.from(clock.instant().minus(olderThan)))
        .param("limit", limit)
        .query((rs, row) -> new InFlight(rs.getObject("id", UUID.class), rs.getTimestamp("updated_at").toInstant()))
        .list();
  }

  /**
   * Takes a stale transfer for recovery. Only one caller wins: the update matches only while the
   * transfer still carries the timestamp the caller saw.
   */
  public boolean claim(InFlight transfer) {
    return jdbc.sql(
                """
                UPDATE transfers SET updated_at = :now
                WHERE id = :id AND updated_at = :seen
                  AND state IN ('INITIATED', 'SCREENING', 'RESERVING', 'SETTLING')
                """)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", transfer.transferId())
            .param("seen", Timestamp.from(transfer.updatedAt()))
            .update()
        == 1;
  }

  public Optional<Transfer> find(UUID transferId) {
    return findById(transferId, false);
  }

  public record InFlight(UUID transferId, Instant updatedAt) {}

  public record Review(
      UUID transferId,
      Money amount,
      double score,
      List<String> reasonCodes,
      String modelVersion,
      Instant heldAt,
      String decision,
      String decidedBy,
      Instant decidedAt) {}

  private List<Review> reviews(String where, int limit, UUID transferId) {
    var query =
        jdbc.sql(
            """
            SELECT r.*, t.amount, t.currency
            FROM fraud_reviews r JOIN transfers t ON t.id = r.transfer_id
            """
                + where);
    if (transferId != null) {
      query = query.param("id", transferId);
    }
    if (where.contains(":limit")) {
      query = query.param("limit", limit);
    }
    return query
        .query(
            (rs, row) -> {
              String codes = rs.getString("reason_codes");
              Timestamp decidedAt = rs.getTimestamp("decided_at");
              return new Review(
                  rs.getObject("transfer_id", UUID.class),
                  new Money(rs.getBigDecimal("amount"), Currency.getInstance(rs.getString("currency"))),
                  rs.getDouble("score"),
                  codes.isEmpty() ? List.of() : List.of(codes.split(",")),
                  rs.getString("model_version"),
                  rs.getTimestamp("held_at").toInstant(),
                  rs.getString("decision"),
                  rs.getString("decided_by"),
                  decidedAt == null ? null : decidedAt.toInstant());
            })
        .list();
  }

  private Transfer applyTransition(
      UUID transferId,
      TransferState next,
      String failureReason,
      Double fraudScore,
      boolean fallback,
      Map<String, Object> detail) {
    Transfer current = findById(transferId, true).orElseThrow(TransferNotFoundException::new);
    if (!current.state().canTransitionTo(next)) {
      throw new InvalidTransferTransitionException(current.state(), next);
    }
    Instant now = clock.instant();
    jdbc.sql(
            """
            UPDATE transfers
            SET state = :state, failure_reason = :reason, fraud_score = COALESCE(:score, fraud_score),
                fraud_fallback = fraud_fallback OR :fallback, updated_at = :now
            WHERE id = :id
            """)
        .param("state", next.name())
        .param("reason", failureReason)
        .param("score", fraudScore)
        .param("fallback", fallback)
        .param("now", Timestamp.from(now))
        .param("id", transferId)
        .update();
    appendStep(transferId, next, "COMPLETED", detail, now);
    appendEvent(
        "TransferStateChanged",
        transferId,
        now,
        failureReason == null
            ? Map.of("state", next.name())
            : Map.of("state", next.name(), "failureReason", failureReason));
    return findById(transferId, false).orElseThrow(TransferNotFoundException::new);
  }

  public Transfer get(String ownerSubject, UUID transferId) {
    return jdbc.sql("SELECT * FROM transfers WHERE id = :id AND owner_subject = :owner")
        .param("id", transferId)
        .param("owner", ownerSubject)
        .query(TransferService::map)
        .optional()
        .orElseThrow(TransferNotFoundException::new);
  }

  public List<Transfer> list(String ownerSubject, int limit) {
    return jdbc.sql(
            """
            SELECT * FROM transfers
            WHERE owner_subject = :owner
            ORDER BY created_at DESC, id DESC
            LIMIT :limit
            """)
        .param("owner", ownerSubject)
        .param("limit", limit)
        .query(TransferService::map)
        .list();
  }

  private Optional<Transfer> replay(Start command) {
    return replay(
        command.ownerSubject(),
        command.idempotencyKey(),
        command.sourceAccountId(),
        command.destinationIban(),
        command.amount(),
        command.reference());
  }

  public Optional<Transfer> replay(
      String ownerSubject,
      String idempotencyKey,
      UUID sourceAccountId,
      String destinationIban,
      Money amount,
      String reference) {
    String requestHash = requestHash(sourceAccountId, destinationIban, amount, reference);
    return jdbc.sql(
            """
            SELECT t.*, k.request_hash
            FROM idempotency_keys k JOIN transfers t ON t.id = k.transfer_id
            WHERE k.owner_subject = :owner AND k.idem_key = :key
            """)
        .param("owner", ownerSubject)
        .param("key", idempotencyKey)
        .query(
            (rs, row) -> {
              if (!rs.getString("request_hash").equals(requestHash)) {
                throw new IdempotencyKeyReusedException();
              }
              Transfer transfer = map(rs, row);
              return new Transfer(
                  transfer.transferId(),
                  transfer.ownerSubject(),
                  transfer.customerId(),
                  transfer.sourceAccountId(),
                  transfer.destinationIban(),
                  transfer.amount(),
                  transfer.reference(),
                  transfer.state(),
                  transfer.failureReason(),
                  transfer.fraudScore(),
                  transfer.fraudFallback(),
                  transfer.createdAt(),
                  transfer.updatedAt(),
                  true);
            })
        .optional();
  }

  private static String requestHash(
      UUID sourceAccountId, String destinationIban, Money amount, String reference) {
    return sha256(
        sourceAccountId
            + "|"
            + destinationIban
            + "|"
            + amount.amount().toPlainString()
            + "|"
            + amount.currency().getCurrencyCode()
            + "|"
            + (reference == null ? "<null>" : reference));
  }

  private Optional<Transfer> findById(UUID transferId, boolean forUpdate) {
    return jdbc.sql("SELECT * FROM transfers WHERE id = :id" + (forUpdate ? " FOR UPDATE" : ""))
        .param("id", transferId)
        .query(TransferService::map)
        .optional();
  }

  private void appendStep(
      UUID transferId, TransferState state, String status, Map<String, Object> detail, Instant now) {
    jdbc.sql(
            """
            INSERT INTO saga_steps (id, transfer_id, step_name, status, detail, started_at, completed_at)
            VALUES (:id, :transfer, :name, :status, CAST(:detail AS JSONB), :now, :now)
            """)
        .param("id", UUID.randomUUID())
        .param("transfer", transferId)
        .param("name", state.name())
        .param("status", status)
        .param("detail", json.writeValueAsString(detail))
        .param("now", Timestamp.from(now))
        .update();
  }

  private void appendEvent(String type, UUID transferId, Instant now, Object payload) {
    jdbc.sql(
            """
            INSERT INTO outbox
                (id, aggregatetype, aggregateid, type, payload, occurred_at, traceparent)
            VALUES (:id, 'payment', :transfer, :type, CAST(:payload AS JSONB), :now, :traceparent)
            """)
        .param("id", UUID.randomUUID())
        .param("transfer", transferId.toString())
        .param("type", type)
        .param("payload", json.writeValueAsString(payload))
        .param("now", Timestamp.from(now))
        .param("traceparent", trace.traceparent())
        .update();
  }

  private void appendEvent(String type, UUID transferId, Instant now, Start command) {
    appendEvent(
        type,
        transferId,
        now,
        Map.of(
            "transferId", transferId.toString(),
            "customerId", command.customerId().toString(),
            "sourceAccountId", command.sourceAccountId().toString(),
            "destinationIban", command.destinationIban(),
            "amount",
            Map.of(
                "amount", command.amount().amount().toPlainString(),
                "currency", command.amount().currency().getCurrencyCode())));
  }

  private static Transfer map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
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

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static final class DuplicateTransferException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class IdempotencyKeyReusedException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class TransferNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class InvalidTransferTransitionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public InvalidTransferTransitionException(TransferState current, TransferState next) {
      super("Transfer cannot move from " + current + " to " + next);
    }
  }
}
