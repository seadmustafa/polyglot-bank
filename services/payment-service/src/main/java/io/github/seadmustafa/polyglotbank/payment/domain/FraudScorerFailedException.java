package io.github.seadmustafa.polyglotbank.payment.domain;

/** The fraud scorer failed in a way the fallback does not cover; the saga waits for recovery. */
public final class FraudScorerFailedException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public FraudScorerFailedException(String message, Throwable cause) {
    super(message, cause);
  }
}
