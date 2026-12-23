package io.github.seadmustafa.polyglotbank.ledger.application;

import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountEvent;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountOutbox;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus;
import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.FundingRequests;
import io.github.seadmustafa.polyglotbank.ledger.domain.Journal;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/** Provides an authenticated, idempotent funding operation for local journeys and tests. */
@Service
public class FundingService {

  private final AccountRepository accounts;
  private final FundingRequests requests;
  private final Journal journal;
  private final AccountOutbox outbox;
  private final TransactionOperations tx;
  private final Clock clock;

  public FundingService(
      AccountRepository accounts,
      FundingRequests requests,
      Journal journal,
      AccountOutbox outbox,
      TransactionOperations tx,
      Clock clock) {
    this.accounts = accounts;
    this.requests = requests;
    this.journal = journal;
    this.outbox = outbox;
    this.tx = tx;
    this.clock = clock;
  }

  public record Fund(String ownerSubject, UUID accountId, String idempotencyKey, Money amount) {
    String requestHash() {
      return Hashing.sha256Hex(
          accountId
              + "|"
              + amount.amount().toPlainString()
              + "|"
              + amount.currency().getCurrencyCode());
    }
  }

  public record Funded(Account account, Balances balances, boolean replayed) {}

  public Funded fund(Fund command) {
    if (!command.amount().isPositive()) {
      throw new IllegalArgumentException("Deposit amount must be positive");
    }
    Optional<Funded> replay = replay(command);
    if (replay.isPresent()) {
      return replay.get();
    }
    try {
      return tx.execute(status -> deposit(command));
    } catch (DuplicateFundingException e) {
      return replay(command)
          .orElseThrow(() -> new IllegalStateException("funding idempotency key vanished", e));
    }
  }

  private Funded deposit(Fund command) {
    Account account =
        accounts
            .lockByIdAndOwner(command.accountId(), command.ownerSubject())
            .orElseThrow(AccountNotFoundException::new);
    if (account.status() != AccountStatus.ACTIVE) {
      throw new AccountUnavailableException();
    }
    if (!account.currency().equals(command.amount().currency())) {
      throw new CurrencyMismatchException();
    }
    UUID journalId = UUID.randomUUID();
    Instant now = clock.instant();
    if (!requests.saveIfAbsent(
        command.ownerSubject(), command.idempotencyKey(), command.requestHash(), journalId, now)) {
      throw new DuplicateFundingException();
    }
    journal.recordDeposit(
        journalId,
        account.id(),
        command.amount(),
        "deposit:" + command.ownerSubject() + ":" + command.idempotencyKey(),
        now);
    outbox.append(new AccountEvent.FundsDeposited(account.id(), command.amount(), now));
    Balances balances = accounts.balances(account.id());
    requests.recordBalances(command.ownerSubject(), command.idempotencyKey(), balances);
    return new Funded(account, balances, false);
  }

  /** The balances the first request with this key produced, as long as the request is the same. */
  private Optional<Funded> replay(Fund command) {
    return requests
        .find(command.ownerSubject(), command.idempotencyKey())
        .map(
            existing -> {
              if (!existing.requestHash().equals(command.requestHash())) {
                throw new AccountService.IdempotencyKeyReusedException();
              }
              Account account =
                  accounts
                      .findByIdAndOwner(command.accountId(), command.ownerSubject())
                      .orElseThrow(AccountNotFoundException::new);
              Money booked = new Money(existing.bookedBalance(), account.currency());
              Money available = new Money(existing.availableBalance(), account.currency());
              return new Funded(account, new Balances(available, booked), true);
            });
  }

  private static final class DuplicateFundingException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class AccountNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class AccountUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class CurrencyMismatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
