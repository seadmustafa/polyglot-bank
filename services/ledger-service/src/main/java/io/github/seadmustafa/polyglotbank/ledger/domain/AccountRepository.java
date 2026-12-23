package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistence port for accounts. Every read is scoped to the owner. */
public interface AccountRepository {

  long nextAccountNumber();

  void insert(Account account);

  List<Account> findByOwner(String ownerSubject);

  Optional<Account> findByIdAndOwner(UUID id, String ownerSubject);

  Balances balances(UUID accountId);

  int countOpenByOwner(String ownerSubject);

  /** The owner's account, locked for the rest of the transaction. */
  Optional<Account> lockByIdAndOwner(UUID id, String ownerSubject);

  /** Both accounts, locked in id order so that two opposite transfers cannot deadlock. */
  List<Account> lockAll(UUID first, UUID second);

  Optional<UUID> findIdByIban(Iban iban);

  /** Transfers booked out of the account since the instant, plus its active holds made since then. */
  Money sentSince(UUID accountId, Currency currency, Instant since);
}
