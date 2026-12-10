package io.github.seadmustafa.polyglotbank.ledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Ledger service: owns accounts, holds and the double-entry journal.
 *
 * <p>Phase 1 ships the runnable shell and the {@code Money} value object. Accounts, postings, the
 * outbox and the inbox arrive in Phases 2 and 3.
 */
@SpringBootApplication
public class LedgerServiceApplication {

  public static void main(String[] args) {
    SpringApplication.run(LedgerServiceApplication.class, args);
  }
}
