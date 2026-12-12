package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.time.Instant;
import java.util.Currency;
import java.util.Objects;
import java.util.UUID;

/**
 * A current account. Balances are not stored here: they are derived from the journal (Phase 3).
 *
 * @param ownerSubject identity-provider subject of the owner; every read is scoped by it
 */
public record Account(
    UUID id,
    String ownerSubject,
    UUID customerId,
    long accountNumber,
    Iban iban,
    Currency currency,
    AccountStatus status,
    Money dailyTransferLimit,
    Instant openedAt) {

  public Account {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(ownerSubject, "ownerSubject");
    Objects.requireNonNull(customerId, "customerId");
    Objects.requireNonNull(iban, "iban");
    Objects.requireNonNull(currency, "currency");
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(dailyTransferLimit, "dailyTransferLimit");
    Objects.requireNonNull(openedAt, "openedAt");
    if (!dailyTransferLimit.currency().equals(currency) || !dailyTransferLimit.isPositive()) {
      throw new IllegalArgumentException("Daily limit must be positive and in the account currency");
    }
  }

  /** Opens an active account with the default limit for its currency. */
  public static Account open(
      UUID id, String ownerSubject, UUID customerId, long accountNumber, Currency currency, Instant now) {
    return new Account(
        id,
        ownerSubject,
        customerId,
        accountNumber,
        Iban.turkish(accountNumber),
        currency,
        AccountStatus.ACTIVE,
        defaultDailyLimit(currency),
        now);
  }

  /** Default daily transfer limits per currency. */
  public static Money defaultDailyLimit(Currency currency) {
    return switch (currency.getCurrencyCode()) {
      case "TRY" -> Money.of("100000", "TRY");
      case "EUR" -> Money.of("5000", "EUR");
      default -> throw new IllegalArgumentException("Unsupported currency " + currency);
    };
  }

  /** The event that announces this account to other services. */
  public AccountEvent.AccountOpened opened() {
    return new AccountEvent.AccountOpened(id, customerId, iban.value(), currency.getCurrencyCode(), openedAt);
  }
}
