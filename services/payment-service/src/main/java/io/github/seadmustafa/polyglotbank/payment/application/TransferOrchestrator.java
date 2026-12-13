package io.github.seadmustafa.polyglotbank.payment.application;

import io.github.seadmustafa.polyglotbank.fraud.v1.Decision;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferResponse;
import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.fraud.FraudScorerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.LedgerCommandException;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.LedgerRejectedException;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.LedgerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.Reservation;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.InvalidTransferTransitionException;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.Review;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Coordinates the fraud, reserve and settle steps of a transfer. Every state is persisted before
 * the next call, and every ledger command is idempotent per transfer, so the saga can be resumed
 * from its last saved state: by the request that started it, by an analyst's decision, or by
 * {@link TransferRecovery} after a crash or an outage.
 */
@Service
public class TransferOrchestrator {

  private static final Logger log = LoggerFactory.getLogger(TransferOrchestrator.class);

  /** States in which the saga waits for nobody: it either moves on or has finished. */
  private static final Set<TransferState> STOPPED =
      EnumSet.of(
          TransferState.COMPLETED,
          TransferState.REJECTED,
          TransferState.FAILED,
          TransferState.HELD_FOR_REVIEW);

  private final TransferService transfers;
  private final CustomerClient customers;
  private final FraudScorerClient fraud;
  private final LedgerClient ledger;
  private final BigDecimal fallbackMaxTry;
  private final BigDecimal fallbackMaxEur;

  public record Request(
      String ownerSubject,
      UUID sourceAccountId,
      String destinationIban,
      Money amount,
      String reference,
      String idempotencyKey) {}

  public TransferOrchestrator(
      TransferService transfers,
      CustomerClient customers,
      FraudScorerClient fraud,
      LedgerClient ledger,
      @Value("${polyglot-bank.fraud.fallback-max-try:1000}") BigDecimal fallbackMaxTry,
      @Value("${polyglot-bank.fraud.fallback-max-eur:100}") BigDecimal fallbackMaxEur) {
    this.transfers = transfers;
    this.customers = customers;
    this.fraud = fraud;
    this.ledger = ledger;
    this.fallbackMaxTry = fallbackMaxTry;
    this.fallbackMaxEur = fallbackMaxEur;
  }

  /**
   * Starts a transfer and runs the saga as far as it can go now. The customer's token is used
   * only to confirm their KYC status; ledger commands run under payment-service's own identity.
   */
  public Transfer submit(Request command, String bearerToken) {
    var replay =
        transfers.replay(
            command.ownerSubject(),
            command.idempotencyKey(),
            command.sourceAccountId(),
            command.destinationIban(),
            command.amount(),
            command.reference());
    if (replay.isPresent()) {
      return replay.get();
    }
    var customer = customers.current(bearerToken);
    if (!"APPROVED".equals(customer.kycStatus())) {
      throw new KycNotApprovedException();
    }
    Transfer transfer =
        transfers.start(
            new TransferService.Start(
                command.ownerSubject(),
                customer.customerId(),
                command.sourceAccountId(),
                command.destinationIban(),
                command.amount(),
                command.reference(),
                command.idempotencyKey()));
    return resume(transfer);
  }

  /** Records an analyst's decision on a held transfer; an approval continues the saga. */
  public Review decide(UUID transferId, boolean approve, String note, String analyst) {
    Review review = transfers.decideReview(transferId, approve, note, analyst);
    if (approve) {
      transfers.find(transferId).ifPresent(this::resume);
    }
    return review;
  }

  /**
   * Runs the saga from the transfer's saved state until it finishes or must wait. A dependency
   * that is down leaves the transfer where it is, still in flight; {@link TransferRecovery} picks
   * it up again later. The caller gets the latest saved state either way.
   */
  public Transfer resume(Transfer start) {
    Transfer transfer = start;
    try {
      while (!STOPPED.contains(transfer.state())) {
        transfer =
            switch (transfer.state()) {
              case INITIATED ->
                  transfers.transition(
                      transfer.transferId(), TransferState.SCREENING, null, null, false, Map.of());
              case SCREENING -> screen(transfer);
              case RESERVING -> reserve(transfer);
              case SETTLING -> settle(transfer);
              default ->
                  throw new IllegalStateException("Unexpected non-terminal transfer state " + transfer.state());
            };
      }
      return transfer;
    } catch (LedgerUnavailableException | StatusRuntimeException e) {
      log.warn(
          "Transfer {} paused in {}: a dependency is unavailable; recovery will resume it",
          transfer.transferId(),
          transfer.state());
      return latest(transfer);
    } catch (InvalidTransferTransitionException e) {
      // Another worker (request, recovery or review) moved this transfer first.
      return latest(transfer);
    }
  }

  private Transfer latest(Transfer transfer) {
    return transfers.find(transfer.transferId()).orElse(transfer);
  }

  private Transfer screen(Transfer transfer) {
    final ScoreTransferResponse result;
    try {
      result = fraud.score(transfer, transfer.customerId());
    } catch (StatusRuntimeException e) {
      Status.Code code = e.getStatus().getCode();
      if (code != Status.Code.DEADLINE_EXCEEDED && code != Status.Code.UNAVAILABLE) {
        throw e;
      }
      return fallback(transfer);
    }

    Decision decision = result.getDecision();
    Map<String, Object> detail =
        Map.of("decision", decision.name(), "reasonCodes", result.getReasonCodesList());
    return switch (decision) {
      case DECISION_APPROVE ->
          transfers.transition(
              transfer.transferId(), TransferState.RESERVING, null, result.getScore(), false, detail);
      case DECISION_REVIEW ->
          transfers.holdForReview(
              transfer.transferId(),
              result.getScore(),
              result.getReasonCodesList(),
              result.getModelVersion(),
              false,
              detail);
      case DECISION_DECLINE ->
          transfers.transition(
              transfer.transferId(), TransferState.REJECTED, "FRAUD_DECLINED", result.getScore(), false, detail);
      case DECISION_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalStateException("fraud scorer returned an unknown decision");
    };
  }

  /** ADR 0005: without a score, small transfers go ahead (flagged) and large ones wait for review. */
  private Transfer fallback(Transfer transfer) {
    Map<String, Object> detail = Map.of("fallback", true, "reason", "SCORER_UNAVAILABLE");
    if (belowFallbackLimit(transfer.amount())) {
      return transfers.transition(
          transfer.transferId(), TransferState.RESERVING, null, null, true, detail);
    }
    return transfers.holdForReview(
        transfer.transferId(), 0.0, List.of("SCORER_UNAVAILABLE"), null, true, detail);
  }

  private Transfer reserve(Transfer transfer) {
    try {
      Reservation reservation = ledger.reserve(transfer);
      if (!"ACTIVE".equals(reservation.status()) && !"COMMITTED".equals(reservation.status())) {
        return transfers.transition(
            transfer.transferId(), TransferState.FAILED, "INSUFFICIENT_FUNDS", null, false, Map.of());
      }
      return transfers.transition(
          transfer.transferId(), TransferState.SETTLING, null, null, false, Map.of());
    } catch (LedgerRejectedException e) {
      return transfers.transition(
          transfer.transferId(), TransferState.FAILED, failureReason(e), null, false, Map.of());
    }
  }

  private Transfer settle(Transfer transfer) {
    try {
      Reservation committed = ledger.commit(transfer);
      if ("COMMITTED".equals(committed.status())) {
        return transfers.transition(
            transfer.transferId(), TransferState.COMPLETED, null, null, false, Map.of());
      }
      return compensate(transfer, "DESTINATION_UNAVAILABLE");
    } catch (LedgerCommandException e) {
      String reason =
          e instanceof LedgerRejectedException rejected ? failureReason(rejected) : "DESTINATION_UNAVAILABLE";
      return compensate(transfer, reason);
    }
  }

  /**
   * Releases the hold. If the ledger had in fact committed (the earlier answer was lost), release
   * reports COMMITTED and the transfer completes instead: the ledger is the source of truth.
   */
  private Transfer compensate(Transfer transfer, String reason) {
    Reservation reservation = ledger.release(transfer);
    if ("COMMITTED".equals(reservation.status())) {
      return transfers.transition(
          transfer.transferId(), TransferState.COMPLETED, null, null, false, Map.of());
    }
    if ("RELEASED".equals(reservation.status())) {
      return transfers.transition(
          transfer.transferId(), TransferState.FAILED, reason, null, false, Map.of("compensated", true));
    }
    throw new IllegalStateException("ledger did not confirm reservation compensation");
  }

  private boolean belowFallbackLimit(Money amount) {
    BigDecimal max =
        amount.currency().getCurrencyCode().equals("TRY") ? fallbackMaxTry : fallbackMaxEur;
    return amount.amount().compareTo(max) <= 0;
  }

  private static String failureReason(LedgerRejectedException e) {
    return switch (e.code()) {
      case "INSUFFICIENT_FUNDS", "LIMIT_EXCEEDED", "ACCOUNT_FROZEN" -> e.code();
      default -> "DESTINATION_UNAVAILABLE";
    };
  }

  public static final class KycNotApprovedException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
