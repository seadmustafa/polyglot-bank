package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.time.Instant;
import java.util.UUID;

/** Double-entry journal port: every booking is one transaction with balanced postings. */
public interface Journal {

  /** Money arriving from outside the bank: debits external cash, credits the account. */
  void recordDeposit(UUID journalId, UUID accountId, Money amount, String reference, Instant at);

  /** Money moving between two accounts of the bank: debits the source, credits the destination. */
  void recordTransfer(
      UUID journalId,
      UUID sourceAccountId,
      UUID destinationAccountId,
      Money amount,
      String reference,
      Instant at);
}
