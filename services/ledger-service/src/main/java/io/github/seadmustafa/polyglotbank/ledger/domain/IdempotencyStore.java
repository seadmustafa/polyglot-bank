package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.util.Optional;
import java.util.UUID;

/** Remembers which account a client's Idempotency-Key produced. */
public interface IdempotencyStore {

  /** A key already used by this owner. */
  record Entry(String requestHash, UUID accountId) {}

  Optional<Entry> find(String ownerSubject, String key);

  /** Records the key; returns false when a concurrent request recorded it first. */
  boolean saveIfAbsent(String ownerSubject, String key, String requestHash, UUID accountId);
}
