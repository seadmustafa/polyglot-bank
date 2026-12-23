package io.github.seadmustafa.polyglotbank.payment.domain;

/** The fraud scorer did not answer in time, so the saga may use the fallback of ADR 0005. */
public final class FraudScorerUnavailableException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public FraudScorerUnavailableException(Throwable cause) {
    super("fraud scorer did not answer in time", cause);
  }
}
