package io.github.seadmustafa.polyglotbank.payment.domain;

/** The ledger did not answer, even after retries; the saga waits for recovery. */
public final class LedgerUnavailableException extends LedgerCommandException {
  private static final long serialVersionUID = 1L;

  public LedgerUnavailableException(String message) {
    super(message, null);
  }

  public LedgerUnavailableException(String message, Throwable cause) {
    super(message, cause);
  }
}
