package io.github.seadmustafa.polyglotbank.payment.domain;

/** Port to customer-service. */
public interface CustomerDirectory {

  /**
   * The customer the bearer token belongs to.
   *
   * @throws CustomerUnavailableException when customer-service cannot answer now
   */
  CustomerProfile current(String bearerToken);
}
