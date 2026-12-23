package io.github.seadmustafa.polyglotbank.payment.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for transfers and their idempotency keys. */
public interface TransferRepository {

  /** The transfer an Idempotency-Key produced, with the hash of the request that used it. */
  record KeyedTransfer(String requestHash, Transfer transfer) {}

  Optional<KeyedTransfer> findByIdempotencyKey(String ownerSubject, String key);

  /** Records the key; returns false when a concurrent request recorded it first. */
  boolean saveIdempotencyKey(
      String ownerSubject, String key, String requestHash, UUID transferId, Instant at);

  void insert(Transfer transfer);

  Optional<Transfer> findById(UUID transferId);

  /** The transfer, locked for the rest of the transaction. */
  Optional<Transfer> lockById(UUID transferId);

  Optional<Transfer> findByIdAndOwner(UUID transferId, String ownerSubject);

  /** The owner's transfers, newest first. */
  List<Transfer> listByOwner(String ownerSubject, int limit);

  /** Moves the transfer; a null score keeps the last one, and a fallback once seen stays set. */
  void updateState(
      UUID transferId,
      TransferState state,
      String failureReason,
      Double fraudScore,
      boolean fraudFallback,
      Instant at);

  /** In-flight transfers that have not moved since the cutoff, oldest first. */
  List<InFlightTransfer> staleInFlight(Instant cutoff, int limit);

  /**
   * Takes a stale transfer for recovery. Only one caller wins: the claim succeeds only while the
   * transfer still carries the timestamp the caller saw.
   */
  boolean claim(InFlightTransfer transfer, Instant now);
}
