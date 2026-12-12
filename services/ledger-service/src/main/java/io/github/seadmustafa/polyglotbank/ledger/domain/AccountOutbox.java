package io.github.seadmustafa.polyglotbank.ledger.domain;

/** Outbox port: events written here commit or roll back with the state change. */
public interface AccountOutbox {

  void append(AccountEvent event);
}
