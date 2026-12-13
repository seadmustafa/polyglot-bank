package io.github.seadmustafa.polyglotbank.payment.adapter.fraud;

import io.github.seadmustafa.polyglotbank.fraud.v1.FraudServiceGrpc;
import io.github.seadmustafa.polyglotbank.fraud.v1.Money;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferRequest;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferResponse;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.Transfer;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class FraudScorerClient {

  private final FraudServiceGrpc.FraudServiceBlockingStub stub;
  private final Duration deadline;

  public FraudScorerClient(
      io.grpc.ManagedChannel channel,
      @Value("${polyglot-bank.fraud.deadline:50ms}") Duration deadline) {
    this.stub = FraudServiceGrpc.newBlockingStub(channel);
    this.deadline = deadline;
  }

  public ScoreTransferResponse score(Transfer transfer, UUID customerId) {
    ScoreTransferRequest request =
        ScoreTransferRequest.newBuilder()
            .setTransferId(transfer.transferId().toString())
            .setCustomerId(customerId.toString())
            .setSourceAccountId(transfer.sourceAccountId().toString())
            .setDestinationIban(transfer.destinationIban())
            .setAmount(
                Money.newBuilder()
                    .setAmount(transfer.amount().amount().toPlainString())
                    .setCurrency(transfer.amount().currency().getCurrencyCode())
                    .build())
            .setSubmittedAt(transfer.createdAt().toString())
            .setDeviceHash("")
            .build();
    return stub.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS).scoreTransfer(request);
  }
}
