package io.github.seadmustafa.polyglotbank.payment.domain;

/** Customer-service did not answer; the request can be retried later. */
public final class CustomerUnavailableException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public CustomerUnavailableException(Throwable cause) {
    super("customer service is unavailable", cause);
  }
}
