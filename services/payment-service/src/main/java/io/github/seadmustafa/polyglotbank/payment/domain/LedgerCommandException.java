package io.github.seadmustafa.polyglotbank.payment.domain;

/** A ledger command did not succeed. */
public abstract class LedgerCommandException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  protected LedgerCommandException(String message, Throwable cause) {
    super(message, cause);
  }
}
