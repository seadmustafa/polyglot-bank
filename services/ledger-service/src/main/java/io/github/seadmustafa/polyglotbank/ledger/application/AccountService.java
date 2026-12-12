package io.github.seadmustafa.polyglotbank.ledger.application;

import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountOutbox;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.CustomerDirectory;
import io.github.seadmustafa.polyglotbank.ledger.domain.IdempotencyStore;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Account use cases. The remote KYC lookup happens before the transaction opens, so a slow
 * customer service never holds database locks or connections.
 */
@Service
public class AccountService {

  private final AccountRepository accounts;
  private final AccountOutbox outbox;
  private final IdempotencyStore idempotency;
  private final CustomerDirectory customers;
  private final TransactionOperations tx;
  private final Clock clock;
  private final int maxOpenPerCustomer;

  public AccountService(
      AccountRepository accounts,
      AccountOutbox outbox,
      IdempotencyStore idempotency,
      CustomerDirectory customers,
      TransactionOperations tx,
      Clock clock,
      @Value("${polyglot-bank.accounts.max-open-per-customer:4}") int maxOpenPerCustomer) {
    this.accounts = accounts;
    this.outbox = outbox;
    this.idempotency = idempotency;
    this.customers = customers;
    this.tx = tx;
    this.clock = clock;
    this.maxOpenPerCustomer = maxOpenPerCustomer;
  }

  /** What the caller asked for. */
  public record OpenAccount(String ownerSubject, Currency currency, String idempotencyKey) {

    /** Fingerprint of the request body, compared when a key is reused. */
    public String requestHash() {
      return Hashing.sha256Hex("open-account|" + currency.getCurrencyCode());
    }
  }

  /** The account, and whether this response replays an earlier request. */
  public record Opened(Account account, Balances balances, boolean replayed) {}

  /** An account with its balances. */
  public record AccountView(Account account, Balances balances) {}

  public Opened open(OpenAccount cmd) {
    Optional<Opened> replay = replay(cmd);
    if (replay.isPresent()) {
      return replay.get();
    }

    CustomerDirectory.CustomerProfile profile = customers.currentCustomer();
    if (!profile.kycApproved()) {
      throw new KycNotApprovedException();
    }

    try {
      Account account =
          tx.execute(
              status -> {
                if (accounts.countOpenByOwner(cmd.ownerSubject()) >= maxOpenPerCustomer) {
                  throw new AccountLimitReachedException(maxOpenPerCustomer);
                }
                Account opened =
                    Account.open(
                        UUID.randomUUID(),
                        cmd.ownerSubject(),
                        profile.customerId(),
                        accounts.nextAccountNumber(),
                        cmd.currency(),
                        // Postgres keeps microseconds; truncate so a replay returns identical JSON.
                        clock.instant().truncatedTo(ChronoUnit.MICROS));
                accounts.insert(opened);
                if (!idempotency.saveIfAbsent(
                    cmd.ownerSubject(), cmd.idempotencyKey(), cmd.requestHash(), opened.id())) {
                  // A concurrent retry won the race: undo ours and replay theirs.
                  throw new ConcurrentDuplicateException();
                }
                outbox.append(opened.opened());
                return opened;
              });
      return new Opened(account, Balances.zero(cmd.currency()), false);
    } catch (ConcurrentDuplicateException e) {
      return replay(cmd).orElseThrow(() -> new IllegalStateException("idempotency key vanished", e));
    }
  }

  public List<AccountView> list(String ownerSubject) {
    return accounts.findByOwner(ownerSubject).stream()
        .map(a -> new AccountView(a, Balances.zero(a.currency())))
        .toList();
  }

  public Optional<AccountView> get(String ownerSubject, UUID accountId) {
    return accounts
        .findByIdAndOwner(accountId, ownerSubject)
        .map(a -> new AccountView(a, Balances.zero(a.currency())));
  }

  private Optional<Opened> replay(OpenAccount cmd) {
    return idempotency
        .find(cmd.ownerSubject(), cmd.idempotencyKey())
        .map(
            entry -> {
              if (!entry.requestHash().equals(cmd.requestHash())) {
                throw new IdempotencyKeyReusedException();
              }
              Account account =
                  accounts
                      .findByIdAndOwner(entry.accountId(), cmd.ownerSubject())
                      .orElseThrow(() -> new IllegalStateException("account of an idempotency key is missing"));
              return new Opened(account, Balances.zero(account.currency()), true);
            });
  }

  /** Accounts can be opened only after identity verification. */
  public static final class KycNotApprovedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public KycNotApprovedException() {
      super("Identity verification is not approved");
    }
  }

  /** The customer already has the maximum number of open accounts. */
  public static final class AccountLimitReachedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public AccountLimitReachedException(int max) {
      super("A customer may hold at most " + max + " open accounts");
    }
  }

  /** The Idempotency-Key was already used with a different request body. */
  public static final class IdempotencyKeyReusedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public IdempotencyKeyReusedException() {
      super("Idempotency-Key reused with a different request");
    }
  }

  private static final class ConcurrentDuplicateException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
