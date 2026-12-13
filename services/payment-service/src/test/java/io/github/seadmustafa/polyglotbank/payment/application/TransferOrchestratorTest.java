package io.github.seadmustafa.polyglotbank.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.fraud.FraudScorerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransferOrchestratorTest {

  @Test
  void idempotentReplayDoesNotRequireCustomerService() {
    TransferService transfers = mock(TransferService.class);
    CustomerClient customers = mock(CustomerClient.class);
    FraudScorerClient fraud = mock(FraudScorerClient.class);
    LedgerClient ledger = mock(LedgerClient.class);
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
}
