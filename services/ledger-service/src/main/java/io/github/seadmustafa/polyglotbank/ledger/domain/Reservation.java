package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.util.UUID;

/** Funds held on a source account for one transfer until the transfer is committed or released. */
public record Reservation(
    UUID transferId, UUID sourceAccountId, Money amount, ReservationStatus status) {

  public boolean isActive() {
    return status == ReservationStatus.ACTIVE;
  }

  public Reservation withStatus(ReservationStatus next) {
    return new Reservation(transferId, sourceAccountId, amount, next);
  }
}
