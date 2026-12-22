package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.time.Instant;
import java.util.UUID;

/** Facts the ledger publishes through its outbox. */
public sealed interface AccountEvent {

  UUID accountId();

  Instant occurredAt();

  /** An account was opened; mirrors the AccountOpened Avro contract. */
  record AccountOpened(UUID accountId, UUID customerId, String iban, String currency, Instant occurredAt)
      implements AccountEvent {}

  /** Money arrived from outside the bank. */
  record FundsDeposited(UUID accountId, Money amount, Instant occurredAt) implements AccountEvent {}

  /** Funds were held on the source account for a transfer; {@code accountId} is the source. */
  record FundsReserved(UUID transferId, UUID accountId, Money amount, Instant occurredAt)
      implements AccountEvent {}

  /** A hold became a booked transfer; {@code accountId} is the source. */
  record ReservationCommitted(
      UUID transferId,
      UUID accountId,
      UUID destinationAccountId,
      UUID journalEntryId,
      Money amount,
      Instant occurredAt)
      implements AccountEvent {}

  /** A hold was let go without moving money; {@code accountId} is the source. */
  record ReservationReleased(UUID transferId, UUID accountId, Instant occurredAt)
      implements AccountEvent {}
}
