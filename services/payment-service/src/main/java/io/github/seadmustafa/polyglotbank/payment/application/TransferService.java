package io.github.seadmustafa.polyglotbank.payment.application;

import io.github.seadmustafa.polyglotbank.payment.domain.FraudReview;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudReviewRepository;
import io.github.seadmustafa.polyglotbank.payment.domain.InFlightTransfer;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.SagaLog;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferEvent;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferOutbox;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferRepository;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/** Persists transfer and saga changes with their outbox records in one database transaction. */
@Service
public class TransferService {

  private final TransferRepository transfers;
  private final FraudReviewRepository reviews;
  private final SagaLog saga;
  private final TransferOutbox outbox;
  private final TransactionOperations tx;
  private final Clock clock;

  public TransferService(
      TransferRepository transfers,
      FraudReviewRepository reviews,
      SagaLog saga,
      TransferOutbox outbox,
      TransactionOperations tx,
      Clock clock) {
    this.transfers = transfers;
    this.reviews = reviews;
    this.saga = saga;
    this.outbox = outbox;
    this.tx = tx;
    this.clock = clock;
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

  public Transfer start(Start command) {
    Optional<Transfer> existing = replay(command);
    if (existing.isPresent()) {
      return existing.get();
    }
    try {
      return tx.execute(status -> initiate(command));
    } catch (DuplicateTransferException e) {
      return replay(command)
          .orElseThrow(() -> new IllegalStateException("transfer idempotency key vanished", e));
    }
  }

  private Transfer initiate(Start command) {
    UUID id = UUID.randomUUID();
    Instant now = clock.instant();
    if (!transfers.saveIdempotencyKey(
        command.ownerSubject(), command.idempotencyKey(), command.requestHash(), id, now)) {
      throw new DuplicateTransferException();
    }
    Transfer transfer =
        new Transfer(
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
    transfers.insert(transfer);
    saga.record(id, TransferState.INITIATED, Map.of(), now);
    outbox.append(
        new TransferEvent.TransferInitiated(
            id,
            command.customerId(),
            command.sourceAccountId(),
            command.destinationIban(),
            command.amount(),
            now));
    return transfer;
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
              applyTransition(
                  transferId, TransferState.HELD_FOR_REVIEW, null, score, fallback, detail);
          reviews.open(
              transferId,
              Math.clamp(score, 0.0, 1.0),
              reasonCodes,
              modelVersion == null || modelVersion.isBlank() ? null : modelVersion,
              held.updatedAt());
          return held;
        });
  }

  /** An analyst's verdict on a held transfer: approve resumes the saga, reject ends it. */
  public FraudReview decideReview(UUID transferId, boolean approve, String note, String analyst) {
    return tx.execute(
        status -> {
          FraudReview review =
              reviews.lockByTransferId(transferId).orElseThrow(TransferNotFoundException::new);
          if (review.decision() != null) {
            throw new InvalidTransferTransitionException(
                TransferState.HELD_FOR_REVIEW, TransferState.HELD_FOR_REVIEW);
          }
          String decision = approve ? "APPROVE" : "REJECT";
          reviews.decide(transferId, decision, note, analyst, clock.instant());
          applyTransition(
              transferId,
              approve ? TransferState.RESERVING : TransferState.REJECTED,
              approve ? null : "REVIEW_REJECTED",
              null,
              false,
              Map.of("decision", decision, "analyst", analyst, "note", note));
          return reviews.findByTransferId(transferId).orElseThrow(TransferNotFoundException::new);
        });
  }

  /** Reviews waiting for a decision, oldest first. */
  public List<FraudReview> pendingReviews(int limit) {
    return reviews.pending(limit);
  }

  /** In-flight transfers that have not moved for {@code olderThan}, oldest first. */
  public List<InFlightTransfer> staleInFlight(Duration olderThan, int limit) {
    return transfers.staleInFlight(clock.instant().minus(olderThan), limit);
  }

  /** Takes a stale transfer for recovery; only one caller wins. */
  public boolean claim(InFlightTransfer transfer) {
    return transfers.claim(transfer, clock.instant());
  }

  public Optional<Transfer> find(UUID transferId) {
    return transfers.findById(transferId);
  }

  public Transfer get(String ownerSubject, UUID transferId) {
    return transfers
        .findByIdAndOwner(transferId, ownerSubject)
        .orElseThrow(TransferNotFoundException::new);
  }

  public List<Transfer> list(String ownerSubject, int limit) {
    return transfers.listByOwner(ownerSubject, limit);
  }

  public Optional<Transfer> replay(
      String ownerSubject,
      String idempotencyKey,
      UUID sourceAccountId,
      String destinationIban,
      Money amount,
      String reference) {
    String requestHash = requestHash(sourceAccountId, destinationIban, amount, reference);
    return transfers
        .findByIdempotencyKey(ownerSubject, idempotencyKey)
        .map(
            keyed -> {
              if (!keyed.requestHash().equals(requestHash)) {
                throw new IdempotencyKeyReusedException();
              }
              return keyed.transfer().asReplay();
            });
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

  private Transfer applyTransition(
      UUID transferId,
      TransferState next,
      String failureReason,
      Double fraudScore,
      boolean fallback,
      Map<String, Object> detail) {
    Transfer current = transfers.lockById(transferId).orElseThrow(TransferNotFoundException::new);
    if (!current.state().canTransitionTo(next)) {
      throw new InvalidTransferTransitionException(current.state(), next);
    }
    Instant now = clock.instant();
    transfers.updateState(transferId, next, failureReason, fraudScore, fallback, now);
    saga.record(transferId, next, detail, now);
    outbox.append(new TransferEvent.TransferStateChanged(transferId, next, failureReason, now));
    return transfers.findById(transferId).orElseThrow(TransferNotFoundException::new);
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

  private static String sha256(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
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
