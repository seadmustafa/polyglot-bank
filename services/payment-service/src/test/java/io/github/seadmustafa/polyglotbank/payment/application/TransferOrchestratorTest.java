package io.github.seadmustafa.polyglotbank.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerDirectory;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudAssessment;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudDecision;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorer;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorerFailedException;
import io.github.seadmustafa.polyglotbank.payment.domain.Ledger;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransferOrchestratorTest {

  @Test
  void idempotentReplayDoesNotRequireCustomerService() {
    TransferService transfers = mock(TransferService.class);
    CustomerDirectory customers = mock(CustomerDirectory.class);
    FraudScorer fraud = mock(FraudScorer.class);
    Ledger ledger = mock(Ledger.class);
    TransferOrchestrator orchestrator =
        new TransferOrchestrator(
            transfers, customers, fraud, ledger, Money.of("1000", "TRY").amount(), Money.of("100", "EUR").amount());
    UUID sourceAccountId = UUID.randomUUID();
    Money amount = Money.of("125.50", "TRY");
    Transfer replayed =
        new Transfer(
            UUID.randomUUID(),
            "customer-subject",
            UUID.randomUUID(),
            sourceAccountId,
            "TR000000000000000000000000",
            amount,
            null,
            TransferState.COMPLETED,
            null,
            null,
            false,
            Instant.parse("2025-01-01T00:00:00Z"),
            Instant.parse("2025-01-01T00:00:01Z"),
            true);
    TransferOrchestrator.Request request =
        new TransferOrchestrator.Request(
            "customer-subject",
            sourceAccountId,
            replayed.destinationIban(),
            amount,
            null,
            "2a3b4c5d-6e7f-4a1b-8c9d-0e1f2a3b4c5d");
    when(transfers.replay(
            request.ownerSubject(),
            request.idempotencyKey(),
            request.sourceAccountId(),
            request.destinationIban(),
            request.amount(),
            request.reference()))
        .thenReturn(Optional.of(replayed));

    Transfer actual = orchestrator.submit(request, "bearer-token");

    assertThat(actual).isSameAs(replayed);
    verifyNoInteractions(customers, fraud, ledger);
  }

  @Test
  void aDeclinedTransferIsRejectedWithoutTouchingTheLedger() {
    Fixture f = new Fixture();
    Transfer screening = f.transfer(TransferState.SCREENING);
    when(f.fraud.score(screening))
        .thenReturn(new FraudAssessment(FraudDecision.DECLINE, 0.97, List.of("MULE_PATTERN"), "rules-1"));
    when(f.transfers.transition(
            eq(screening.transferId()),
            eq(TransferState.REJECTED),
            eq("FRAUD_DECLINED"),
            eq(0.97),
            eq(false),
            anyMap()))
        .thenReturn(f.transfer(TransferState.REJECTED));

    assertThat(f.orchestrator.resume(screening).state()).isEqualTo(TransferState.REJECTED);
    verifyNoInteractions(f.ledger);
  }

  @Test
  void aFailingScorerPausesTheSagaForRecovery() {
    Fixture f = new Fixture();
    Transfer screening = f.transfer(TransferState.SCREENING);
    when(f.fraud.score(screening))
        .thenThrow(new FraudScorerFailedException("fraud scorer failed with INTERNAL", null));
    when(f.transfers.find(screening.transferId())).thenReturn(Optional.of(screening));

    assertThat(f.orchestrator.resume(screening)).isSameAs(screening);
    verifyNoInteractions(f.ledger);
  }

  /** The orchestrator with every collaborator mocked. */
  private static final class Fixture {
    final TransferService transfers = mock(TransferService.class);
    final CustomerDirectory customers = mock(CustomerDirectory.class);
    final FraudScorer fraud = mock(FraudScorer.class);
    final Ledger ledger = mock(Ledger.class);
    final TransferOrchestrator orchestrator =
        new TransferOrchestrator(
            transfers,
            customers,
            fraud,
            ledger,
            Money.of("1000", "TRY").amount(),
            Money.of("100", "EUR").amount());
    final UUID transferId = UUID.randomUUID();

    Transfer transfer(TransferState state) {
      return new Transfer(
          transferId,
          "customer-subject",
          UUID.fromString("5b6c7d8e-9f0a-4b1c-8d2e-3f4a5b6c7d8e"),
          UUID.fromString("6c7d8e9f-0a1b-4c2d-9e3f-4a5b6c7d8e9f"),
          "TR000000000000000000000000",
          Money.of("125.50", "TRY"),
          null,
          state,
          null,
          null,
          false,
          Instant.parse("2025-01-01T00:00:00Z"),
          Instant.parse("2025-01-01T00:00:01Z"),
          false);
    }
  }
}
