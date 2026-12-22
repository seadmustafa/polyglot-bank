package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for holds. Callers run inside a transaction. */
public interface ReservationRepository {

  /** The transfer's hold, locked for the rest of the transaction. */
  Optional<Reservation> lockByTransferId(UUID transferId);

  void insert(Reservation reservation, Instant at);

  void updateStatus(UUID transferId, ReservationStatus status, Instant at);
}
