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
}
