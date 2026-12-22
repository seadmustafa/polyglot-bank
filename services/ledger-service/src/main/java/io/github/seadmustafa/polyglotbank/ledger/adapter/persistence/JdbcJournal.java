package io.github.seadmustafa.polyglotbank.ledger.adapter.persistence;

import io.github.seadmustafa.polyglotbank.ledger.domain.Journal;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The journal in {@code journal_transactions} and {@code journal_postings}. Each booking writes
 * its debit and credit in one statement, so a journal entry is never left half-posted.
 */
@Repository
class JdbcJournal implements Journal {

  private final JdbcClient jdbc;

  JdbcJournal(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public void recordDeposit(
      UUID journalId, UUID accountId, Money amount, String reference, Instant at) {
    transaction(journalId, "DEPOSIT", reference, at);
    jdbc.sql(
            """
            INSERT INTO journal_postings
              (journal_id, account_id, system_account, direction, amount, currency)
            VALUES
              (:journal, NULL, 'EXTERNAL_CASH', 'DEBIT', :amount, :currency),
              (:journal, :account, NULL, 'CREDIT', :amount, :currency)
            """)
        .param("journal", journalId)
        .param("account", accountId)
        .param("amount", amount.amount())
        .param("currency", amount.currency().getCurrencyCode())
        .update();
  }

  @Override
  public void recordTransfer(
      UUID journalId,
      UUID sourceAccountId,
      UUID destinationAccountId,
      Money amount,
      String reference,
      Instant at) {
    transaction(journalId, "TRANSFER", reference, at);
    jdbc.sql(
            """
            INSERT INTO journal_postings
              (journal_id, account_id, system_account, direction, amount, currency)
            VALUES
              (:journal, :source, NULL, 'DEBIT', :amount, :currency),
              (:journal, :destination, NULL, 'CREDIT', :amount, :currency)
            """)
        .param("journal", journalId)
        .param("source", sourceAccountId)
        .param("destination", destinationAccountId)
        .param("amount", amount.amount())
        .param("currency", amount.currency().getCurrencyCode())
        .update();
  }

  private void transaction(UUID journalId, String kind, String reference, Instant at) {
    jdbc.sql(
            """
            INSERT INTO journal_transactions (id, kind, reference, created_at)
            VALUES (:id, :kind, :reference, :now)
            """)
        .param("id", journalId)
        .param("kind", kind)
        .param("reference", reference)
        .param("now", Timestamp.from(at))
        .update();
  }
}
