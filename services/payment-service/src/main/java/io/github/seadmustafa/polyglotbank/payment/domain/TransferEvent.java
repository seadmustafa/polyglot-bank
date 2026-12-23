package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.UUID;

/** Facts the payment service publishes through its outbox. */
public sealed interface TransferEvent {

  UUID transferId();

  Instant occurredAt();

  /** A transfer was accepted; mirrors the TransferInitiated Avro contract. */
  record TransferInitiated(
      UUID transferId,
      UUID customerId,
      UUID sourceAccountId,
      String destinationIban,
      Money amount,
      Instant occurredAt)
      implements TransferEvent {}

  /** A transfer moved to another saga state; the reason is set only when it failed. */
  record TransferStateChanged(
      UUID transferId, TransferState state, String failureReason, Instant occurredAt)
      implements TransferEvent {}
}
