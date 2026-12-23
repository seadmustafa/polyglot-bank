package io.github.seadmustafa.polyglotbank.payment.domain;

/** Outbox port: events written here commit or roll back with the state change. */
public interface TransferOutbox {

  void append(TransferEvent event);
}
