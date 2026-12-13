package io.github.seadmustafa.polyglotbank.ledger.domain;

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
}
