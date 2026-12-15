package io.github.seadmustafa.polyglotbank.payment.application;

import io.github.seadmustafa.polyglotbank.payment.application.TransferService.InFlight;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Finishes transfers that stopped moving: the service crashed mid-saga, or the fraud scorer, the
 * ledger or Keycloak was unavailable. Each stale transfer is claimed by exactly one worker and
 * resumed from its saved state; because ledger commands are idempotent per transfer, repeating a
 * step that already happened is safe. Without this, a crash could leave a hold on the customer's
 * money for ever.
 */
@Component
@ConditionalOnProperty(name = "polyglot-bank.saga.recovery.enabled", havingValue = "true", matchIfMissing = true)
public class TransferRecovery {

  private static final Logger log = LoggerFactory.getLogger(TransferRecovery.class);

  private final TransferService transfers;
  private final TransferOrchestrator orchestrator;
  private final Duration staleAfter;
  private final int batchSize;

  public TransferRecovery(
      TransferService transfers,
      TransferOrchestrator orchestrator,
      @Value("${polyglot-bank.saga.recovery.stale-after:30s}") Duration staleAfter,
      @Value("${polyglot-bank.saga.recovery.batch-size:50}") int batchSize) {
    this.transfers = transfers;
    this.orchestrator = orchestrator;
    this.staleAfter = staleAfter;
    this.batchSize = batchSize;
  }

  @Scheduled(
      fixedDelayString = "${polyglot-bank.saga.recovery.interval:15s}",
      initialDelayString = "${polyglot-bank.saga.recovery.interval:15s}")
  void scheduled() {
    int resumed = recoverStale();
    if (resumed > 0) {
      log.info("Saga recovery resumed {} transfer(s)", resumed);
    }
  }

  /** Resumes up to one batch of stale transfers; returns how many this worker claimed. */
  public int recoverStale() {
    int claimed = 0;
    for (InFlight candidate : transfers.staleInFlight(staleAfter, batchSize)) {
      if (!transfers.claim(candidate)) {
        continue; // another worker took it
      }
      claimed++;
      transfers.find(candidate.transferId()).ifPresent(orchestrator::resume);
    }
    return claimed;
  }
}
