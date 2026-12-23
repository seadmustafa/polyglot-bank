package io.github.seadmustafa.polyglotbank.payment.domain;

/** What the fraud scorer recommends for a transfer. */
public enum FraudDecision {
  APPROVE,
  REVIEW,
  DECLINE
}
