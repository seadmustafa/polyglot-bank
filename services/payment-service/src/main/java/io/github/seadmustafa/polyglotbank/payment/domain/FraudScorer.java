package io.github.seadmustafa.polyglotbank.payment.domain;

/** Port to fraud-service. */
public interface FraudScorer {

  /**
   * Scores the transfer.
   *
   * @throws FraudScorerUnavailableException when no score came in time; ADR 0005's fallback applies
   * @throws FraudScorerFailedException when the scorer failed in another way; the saga waits
   */
  FraudAssessment score(Transfer transfer);
}
