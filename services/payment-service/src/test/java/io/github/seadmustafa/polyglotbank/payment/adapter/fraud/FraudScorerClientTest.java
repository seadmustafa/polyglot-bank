package io.github.seadmustafa.polyglotbank.payment.adapter.fraud;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.seadmustafa.polyglotbank.fraud.v1.Decision;
import io.github.seadmustafa.polyglotbank.fraud.v1.FraudServiceGrpc;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferRequest;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferResponse;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudAssessment;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudDecision;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorerFailedException;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** The client against an in-process gRPC fraud service: request mapping and error translation. */
class FraudScorerClientTest {

  private static final Transfer TRANSFER =
      new Transfer(
          UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"),
          "owner-subject",
          UUID.fromString("5b6c7d8e-9f0a-4b1c-8d2e-3f4a5b6c7d8e"),
          UUID.fromString("6c7d8e9f-0a1b-4c2d-9e3f-4a5b6c7d8e9f"),
          "TR970099900000001000000002",
          Money.of("125.50", "TRY"),
          null,
          TransferState.SCREENING,
          null,
          null,
          false,
          Instant.parse("2025-01-01T00:00:00Z"),
          Instant.parse("2025-01-01T00:00:00Z"),
          false);

  private final AtomicReference<ScoreTransferRequest> received = new AtomicReference<>();
  private final AtomicReference<Consumer<StreamObserver<ScoreTransferResponse>>> reply =
      new AtomicReference<>();
  private Server server;
  private ManagedChannel channel;
  private FraudScorerClient client;

  @BeforeEach
  void start() throws IOException {
    String name = InProcessServerBuilder.generateName();
    server =
        InProcessServerBuilder.forName(name)
            .directExecutor()
            .addService(
                new FraudServiceGrpc.FraudServiceImplBase() {
                  @Override
                  public void scoreTransfer(
                      ScoreTransferRequest request, StreamObserver<ScoreTransferResponse> observer) {
                    received.set(request);
                    reply.get().accept(observer);
                  }
                })
            .build()
            .start();
    channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    client = new FraudScorerClient(channel, Duration.ofSeconds(5));
  }

  @AfterEach
  void stop() {
    channel.shutdownNow();
    server.shutdownNow();
  }

  @Test
  void sendsTheTransferAndMapsTheAnswer() {
    answer(
        ScoreTransferResponse.newBuilder()
            .setDecision(Decision.DECISION_REVIEW)
            .setScore(0.72)
            .addReasonCodes("NEW_PAYEE_HIGH_AMOUNT")
            .setModelVersion("rules-1")
            .build());

    assertThat(client.score(TRANSFER))
        .isEqualTo(
            new FraudAssessment(
                FraudDecision.REVIEW, 0.72, List.of("NEW_PAYEE_HIGH_AMOUNT"), "rules-1"));
    ScoreTransferRequest sent = received.get();
    assertThat(sent.getTransferId()).isEqualTo(TRANSFER.transferId().toString());
    assertThat(sent.getCustomerId()).isEqualTo(TRANSFER.customerId().toString());
    assertThat(sent.getSourceAccountId()).isEqualTo(TRANSFER.sourceAccountId().toString());
    assertThat(sent.getDestinationIban()).isEqualTo(TRANSFER.destinationIban());
    assertThat(sent.getAmount().getAmount()).isEqualTo(TRANSFER.amount().amount().toPlainString());
    assertThat(sent.getAmount().getCurrency()).isEqualTo("TRY");
  }

  @ParameterizedTest
  @CsvSource({
    "DECISION_APPROVE, APPROVE",
    "DECISION_REVIEW, REVIEW",
    "DECISION_DECLINE, DECLINE"
  })
  void mapsEveryDecision(Decision wire, FraudDecision expected) {
    answer(ScoreTransferResponse.newBuilder().setDecision(wire).setScore(0.5).build());

    assertThat(client.score(TRANSFER).decision()).isEqualTo(expected);
  }

  @Test
  void anUnspecifiedDecisionIsAnError() {
    answer(ScoreTransferResponse.newBuilder().setDecision(Decision.DECISION_UNSPECIFIED).build());

    assertThatThrownBy(() -> client.score(TRANSFER)).isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
  void noTimelyScoreAllowsTheFallback(Status.Code code) {
    reply.set(observer -> observer.onError(Status.fromCode(code).asRuntimeException()));

    assertThatThrownBy(() -> client.score(TRANSFER))
        .isInstanceOf(FraudScorerUnavailableException.class);
  }

  @Test
  void anyOtherFailurePausesTheSaga() {
    reply.set(observer -> observer.onError(Status.INTERNAL.asRuntimeException()));

    assertThatThrownBy(() -> client.score(TRANSFER))
        .isInstanceOf(FraudScorerFailedException.class)
        .hasMessageContaining("INTERNAL");
  }

  private void answer(ScoreTransferResponse response) {
    reply.set(
        observer -> {
          observer.onNext(response);
          observer.onCompleted();
        });
  }
}
