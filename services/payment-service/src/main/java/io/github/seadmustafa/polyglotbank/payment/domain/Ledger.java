package io.github.seadmustafa.polyglotbank.payment.domain;

/**
 * Port to ledger-service. Every command is idempotent per transfer, so the saga may repeat one
 * after a crash or a lost answer.
 *
 * <p>All three throw {@link LedgerUnavailableException} when the ledger cannot answer now and
 * {@link LedgerRejectedException} when it refuses the command.
 */
public interface Ledger {

  /** Holds the amount on the source account. */
  HoldStatus reserve(Transfer transfer);

  /** Books the held amount to the destination. */
  HoldStatus commit(Transfer transfer);

  /** Lets the hold go; reports COMMITTED if the ledger had in fact booked it. */
  HoldStatus release(Transfer transfer);
}
