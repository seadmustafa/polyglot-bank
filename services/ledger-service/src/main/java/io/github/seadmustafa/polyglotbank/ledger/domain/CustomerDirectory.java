package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.util.UUID;

/** Answers who the caller is as a customer, and whether their identity is verified. */
public interface CustomerDirectory {

  /** The caller's customer record, as the customer service reports it. */
  record CustomerProfile(UUID customerId, boolean kycApproved) {}

  /**
   * Looks up the signed-in caller.
   *
   * @throws CustomerDirectoryUnavailableException when the customer service cannot answer
   */
  CustomerProfile currentCustomer();

  /** The customer service is down or refused the call. */
  final class CustomerDirectoryUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public CustomerDirectoryUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
