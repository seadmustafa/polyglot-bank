package io.github.seadmustafa.polyglotbank.payment.adapter.fraud;

import io.github.seadmustafa.polyglotbank.fraud.v1.Decision;
import io.github.seadmustafa.polyglotbank.fraud.v1.FraudServiceGrpc;
import io.github.seadmustafa.polyglotbank.fraud.v1.Money;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferRequest;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferResponse;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudAssessment;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudDecision;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorer;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorerFailedException;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class FraudScorerClient implements FraudScorer {

  private final FraudServiceGrpc.FraudServiceBlockingStub stub;
  private final Duration deadline;

  public FraudScorerClient(
      io.grpc.ManagedChannel channel,
      @Value("${polyglot-bank.fraud.deadline:50ms}") Duration deadline) {
    this.stub = FraudServiceGrpc.newBlockingStub(channel);
    this.deadline = deadline;
  }

  @Override
  public FraudAssessment score(Transfer transfer) {
    ScoreTransferRequest request =
        ScoreTransferRequest.newBuilder()
            .setTransferId(transfer.transferId().toString())
            .setCustomerId(transfer.customerId().toString())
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
    final ScoreTransferResponse response;
    try {
      response =
          stub.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS).scoreTransfer(request);
    } catch (StatusRuntimeException e) {
      Status.Code code = e.getStatus().getCode();
      if (code == Status.Code.DEADLINE_EXCEEDED || code == Status.Code.UNAVAILABLE) {
        throw new FraudScorerUnavailableException(e);
      }
      throw new FraudScorerFailedException("fraud scorer failed with " + code, e);
    }
    return new FraudAssessment(
        decision(response.getDecision()),
        response.getScore(),
        response.getReasonCodesList(),
        response.getModelVersion());
  }

  private static FraudDecision decision(Decision decision) {
    return switch (decision) {
      case DECISION_APPROVE -> FraudDecision.APPROVE;
      case DECISION_REVIEW -> FraudDecision.REVIEW;
      case DECISION_DECLINE -> FraudDecision.DECLINE;
      case DECISION_UNSPECIFIED, UNRECOGNIZED ->
          throw new IllegalStateException("fraud scorer returned an unknown decision");
    };
  }
}
