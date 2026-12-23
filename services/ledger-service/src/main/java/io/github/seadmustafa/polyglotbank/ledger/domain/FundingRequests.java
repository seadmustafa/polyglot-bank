package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Remembers each deposit's Idempotency-Key and the balances it produced, so a retry replays them. */
public interface FundingRequests {

  /** A key already used by this owner, with the balances its deposit left. */
  record Entry(String requestHash, BigDecimal bookedBalance, BigDecimal availableBalance) {}

  Optional<Entry> find(String ownerSubject, String key);

  /** Records the key; returns false when a concurrent request recorded it first. */
  boolean saveIfAbsent(
      String ownerSubject, String key, String requestHash, UUID journalId, Instant at);

  void recordBalances(String ownerSubject, String key, Balances balances);
}
