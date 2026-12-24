package io.github.seadmustafa.polyglotbank.payment.domain;

/** The ledger refused the command, with its HTTP status and problem code. */
public final class LedgerRejectedException extends LedgerCommandException {
  private static final long serialVersionUID = 1L;
  private final int status;
  private final String code;

  public LedgerRejectedException(int status, String code, Throwable cause) {
    super("ledger rejected a transfer command", cause);
    this.status = status;
    this.code = code;
  }

  public int status() {
    return status;
  }

  public String code() {
    return code;
  }
}
