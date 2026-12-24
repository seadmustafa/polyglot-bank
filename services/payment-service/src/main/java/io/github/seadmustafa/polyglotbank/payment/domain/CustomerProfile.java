package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.UUID;

/** The signed-in customer as customer-service knows them. */
public record CustomerProfile(
    UUID customerId, String displayName, String email, String kycStatus, Instant createdAt) {

  public boolean isKycApproved() {
    return "APPROVED".equals(kycStatus);
  }
}
