package io.github.seadmustafa.polyglotbank.payment.application;

import io.github.seadmustafa.polyglotbank.fraud.v1.Decision;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferResponse;
import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.fraud.FraudScorerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.LedgerCommandException;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.LedgerRejectedException;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.Reservation;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Coordinates the fraud, reserve and settle steps; every state is persisted before the next call. */
@Service
public class TransferOrchestrator {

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

  public TransferService.Transfer submit(Request command, String bearerToken) {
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
    TransferService.Transfer transfer =
        transfers.start(
            new TransferService.Start(
                command.ownerSubject(),
                customer.customerId(),
                command.sourceAccountId(),
                command.destinationIban(),
                command.amount(),
                command.reference(),
                command.idempotencyKey()));
    return resume(transfer, customer.customerId(), bearerToken);
  }

  private TransferService.Transfer resume(
      TransferService.Transfer transfer, UUID customerId, String bearerToken) {
    while (!transfer.state().equals(TransferState.COMPLETED)
        && !transfer.state().equals(TransferState.REJECTED)
        && !transfer.state().equals(TransferState.FAILED)
        && !transfer.state().equals(TransferState.HELD_FOR_REVIEW)) {
      switch (transfer.state()) {
        case INITIATED ->
            transfer =
                transfers.transition(
                    transfer.transferId(), TransferState.SCREENING, null, null, false, Map.of());
        case SCREENING -> transfer = screen(transfer, customerId);
        case RESERVING -> transfer = reserve(transfer, bearerToken);
        case SETTLING -> transfer = settle(transfer, bearerToken);
        default -> throw new IllegalStateException("Unexpected non-terminal transfer state " + transfer.state());
      }
    }
    return transfer;
  }

  private TransferService.Transfer screen(TransferService.Transfer transfer, UUID customerId) {
    final ScoreTransferResponse result;
    try {
      result = fraud.score(transfer, customerId);
    } catch (StatusRuntimeException e) {
      if (e.getStatus().getCode() != Status.Code.DEADLINE_EXCEEDED
          && e.getStatus().getCode() != Status.Code.UNAVAILABLE) {
        throw e;
      }
      boolean small = belowFallbackLimit(transfer.amount());
      return transfers.transition(
          transfer.transferId(),
          small ? TransferState.RESERVING : TransferState.HELD_FOR_REVIEW,
          null,
          null,
          true,
          Map.of(
              "decision", small ? "APPROVE" : "REVIEW",
              "fallback", true,
              "reason", "SCORER_UNAVAILABLE"));
    }

    Decision decision = result.getDecision();
    if (decision == Decision.UNRECOGNIZED || decision == Decision.DECISION_UNSPECIFIED) {
      throw new IllegalStateException("fraud scorer returned an unknown decision");
    }
    return switch (decision) {
      case DECISION_APPROVE ->
          transfers.transition(
              transfer.transferId(),
              TransferState.RESERVING,
              null,
              result.getScore(),
              false,
              Map.of("decision", decision.name(), "reasonCodes", result.getReasonCodesList()));
      case DECISION_REVIEW ->
          transfers.transition(
              transfer.transferId(),
              TransferState.HELD_FOR_REVIEW,
              null,
              result.getScore(),
              false,
              Map.of("decision", decision.name(), "reasonCodes", result.getReasonCodesList()));
      case DECISION_DECLINE ->
          transfers.transition(
              transfer.transferId(),
              TransferState.REJECTED,
              "FRAUD_DECLINED",
              result.getScore(),
              false,
              Map.of("decision", decision.name(), "reasonCodes", result.getReasonCodesList()));
      case DECISION_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalStateException("fraud scorer returned an unknown decision");
    };
  }

  private TransferService.Transfer reserve(
      TransferService.Transfer transfer, String bearerToken) {
    try {
      Reservation reservation = ledger.reserve(bearerToken, transfer);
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

  private TransferService.Transfer settle(
      TransferService.Transfer transfer, String bearerToken) {
    try {
      Reservation committed = ledger.commit(bearerToken, transfer);
      if ("COMMITTED".equals(committed.status())) {
        return transfers.transition(
            transfer.transferId(), TransferState.COMPLETED, null, null, false, Map.of());
      }
      return compensate(transfer, bearerToken, "DESTINATION_UNAVAILABLE");
    } catch (LedgerCommandException e) {
      String reason = e instanceof LedgerRejectedException rejected
          ? failureReason(rejected)
          : "DESTINATION_UNAVAILABLE";
      return compensate(transfer, bearerToken, reason);
    }
  }

  private TransferService.Transfer compensate(
      TransferService.Transfer transfer, String bearerToken, String reason) {
    Reservation reservation = ledger.release(bearerToken, transfer);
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
    if (e.code().equals("INSUFFICIENT_FUNDS")) {
      return "INSUFFICIENT_FUNDS";
    }
    if (e.code().equals("LIMIT_EXCEEDED")) {
      return "LIMIT_EXCEEDED";
    }
    if (e.code().equals("ACCOUNT_FROZEN")) {
      return "ACCOUNT_FROZEN";
    }
    return "DESTINATION_UNAVAILABLE";
  }

  public static final class KycNotApprovedException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
