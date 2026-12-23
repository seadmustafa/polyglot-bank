package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.UUID;

/** A customer's transfer and where its saga stands. */
public record Transfer(
    UUID transferId,
    String ownerSubject,
    UUID customerId,
    UUID sourceAccountId,
    String destinationIban,
    Money amount,
    String reference,
    TransferState state,
    String failureReason,
    Double fraudScore,
    boolean fraudFallback,
    Instant createdAt,
    Instant updatedAt,
    boolean replayed) {

  /** The same transfer, marked as returned for a repeated request. */
  public Transfer asReplay() {
    return new Transfer(
        transferId,
        ownerSubject,
        customerId,
        sourceAccountId,
        destinationIban,
        amount,
        reference,
        state,
        failureReason,
        fraudScore,
        fraudFallback,
        createdAt,
        updatedAt,
        true);
  }
}
