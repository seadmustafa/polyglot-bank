package io.github.seadmustafa.polyglotbank.ledger.domain;

/** Where a hold on funds stands: it either becomes a transfer or is let go. */
public enum ReservationStatus {
  ACTIVE,
  COMMITTED,
  RELEASED
}
