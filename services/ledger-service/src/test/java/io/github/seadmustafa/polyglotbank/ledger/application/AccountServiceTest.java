package io.github.seadmustafa.polyglotbank.ledger.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.seadmustafa.polyglotbank.ledger.application.AccountService.OpenAccount;
import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountEvent;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountOutbox;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus;
import io.github.seadmustafa.polyglotbank.ledger.domain.CustomerDirectory;
import io.github.seadmustafa.polyglotbank.ledger.domain.IdempotencyStore;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionOperations;

/** Use-case tests against in-memory adapters: no Spring context, no database. */
class AccountServiceTest {

  static final class InMemoryAccounts implements AccountRepository {
    final AtomicLong sequence = new AtomicLong(1_000_000_000L);
    final List<Account> rows = new ArrayList<>();

    @Override
    public long nextAccountNumber() {
      return sequence.incrementAndGet();
    }

    @Override
    public void insert(Account account) {
      rows.add(account);
    }

    @Override
    public List<Account> findByOwner(String owner) {
      return rows.stream().filter(a -> a.ownerSubject().equals(owner)).toList();
    }

    @Override
    public Optional<Account> findByIdAndOwner(UUID id, String owner) {
      return rows.stream().filter(a -> a.id().equals(id) && a.ownerSubject().equals(owner)).findFirst();
    }

    @Override
    public io.github.seadmustafa.polyglotbank.ledger.domain.Balances balances(UUID accountId) {
      Account account = rows.stream().filter(a -> a.id().equals(accountId)).findFirst().orElseThrow();
      return io.github.seadmustafa.polyglotbank.ledger.domain.Balances.zero(account.currency());
    }

    @Override
    public int countOpenByOwner(String owner) {
      return (int) rows.stream().filter(a -> a.ownerSubject().equals(owner) && a.status() != AccountStatus.CLOSED).count();
    }

    @Override
    public Optional<Account> lockByIdAndOwner(UUID id, String owner) {
      return findByIdAndOwner(id, owner);
    }

    @Override
    public List<Account> lockAll(UUID first, UUID second) {
      throw new UnsupportedOperationException("not used by AccountService");
    }

    @Override
    public Optional<UUID> findIdByIban(io.github.seadmustafa.polyglotbank.ledger.domain.Iban iban) {
      throw new UnsupportedOperationException("not used by AccountService");
    }

    @Override
    public io.github.seadmustafa.polyglotbank.ledger.domain.Money sentSince(
        UUID accountId, Currency currency, Instant since) {
      throw new UnsupportedOperationException("not used by AccountService");
    }
  }

  static final class InMemoryIdempotency implements IdempotencyStore {
    final Map<String, Entry> rows = new HashMap<>();

    @Override
    public Optional<Entry> find(String owner, String key) {
      return Optional.ofNullable(rows.get(owner + "|" + key));
    }

    @Override
    public boolean saveIfAbsent(String owner, String key, String hash, UUID accountId) {
      return rows.putIfAbsent(owner + "|" + key, new Entry(hash, accountId)) == null;
    }
  }

  final InMemoryAccounts accounts = new InMemoryAccounts();
  final InMemoryIdempotency idempotency = new InMemoryIdempotency();
  final List<AccountEvent> events = new ArrayList<>();
  final AccountOutbox outbox = events::add;
  final UUID customerId = UUID.randomUUID();
  boolean kycApproved = true;
  final CustomerDirectory directory = () -> new CustomerDirectory.CustomerProfile(customerId, kycApproved);
  final Clock clock = Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC);

  AccountService service(int max) {
    return new AccountService(accounts, outbox, idempotency, directory, TransactionOperations.withoutTransaction(), clock, max);
  }

  static OpenAccount open(String key, String currency) {
    return new OpenAccount("alice", Currency.getInstance(currency), key);
  }

  @Test
  void opensAnAccountAndPublishesAccountOpened() {
    var opened = service(4).open(open("key-0000000000000001", "TRY"));

    assertThat(opened.replayed()).isFalse();
    assertThat(opened.account().customerId()).isEqualTo(customerId);
    assertThat(opened.balances().available().isZero()).isTrue();
    assertThat(events).containsExactly(opened.account().opened());
  }

  @Test
  void sameKeySameBodyReplaysWithoutASecondAccount() {
    var first = service(4).open(open("key-0000000000000001", "TRY"));
    var again = service(4).open(open("key-0000000000000001", "TRY"));

    assertThat(again.replayed()).isTrue();
    assertThat(again.account().id()).isEqualTo(first.account().id());
    assertThat(accounts.rows).hasSize(1);
    assertThat(events).hasSize(1);
  }

  @Test
  void sameKeyDifferentBodyIsRefused() {
    service(4).open(open("key-0000000000000001", "TRY"));

    assertThatThrownBy(() -> service(4).open(open("key-0000000000000001", "EUR")))
        .isInstanceOf(AccountService.IdempotencyKeyReusedException.class);
  }

  @Test
  void kycMustBeApproved() {
    kycApproved = false;

    assertThatThrownBy(() -> service(4).open(open("key-0000000000000001", "TRY")))
        .isInstanceOf(AccountService.KycNotApprovedException.class);
    assertThat(accounts.rows).isEmpty();
    assertThat(events).isEmpty();
  }

  @Test
  void openAccountsAreCapped() {
    service(2).open(open("key-0000000000000001", "TRY"));
    service(2).open(open("key-0000000000000002", "EUR"));

    assertThatThrownBy(() -> service(2).open(open("key-0000000000000003", "TRY")))
        .isInstanceOf(AccountService.AccountLimitReachedException.class);
  }

  @Test
  void readsAreScopedToTheOwner() {
    var opened = service(4).open(open("key-0000000000000001", "TRY"));

    assertThat(service(4).list("alice")).hasSize(1);
    assertThat(service(4).list("mallory")).isEmpty();
    assertThat(service(4).get("mallory", opened.account().id())).isEmpty();
  }
}
