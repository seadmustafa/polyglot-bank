package io.github.seadmustafa.polyglotbank.payment.domain;

import java.util.List;

/** The fraud scorer's answer: a decision, the risk score behind it and why. */
public record FraudAssessment(
    FraudDecision decision, double score, List<String> reasonCodes, String modelVersion) {

  public FraudAssessment {
    reasonCodes = List.copyOf(reasonCodes);
  }
}
