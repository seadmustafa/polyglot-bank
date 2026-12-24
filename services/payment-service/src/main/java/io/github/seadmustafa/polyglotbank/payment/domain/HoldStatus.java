package io.github.seadmustafa.polyglotbank.payment.domain;

/** The ledger's answer for a transfer's hold on the source account. */
public enum HoldStatus {
  ACTIVE,
  COMMITTED,
  RELEASED
}
