package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.util.Currency;

/**
 * Booked balance (sum of postings) and available balance (booked minus active holds).
 *
 * @param available what the customer can spend now
 * @param booked what has settled
 */
public record Balances(Money available, Money booked) {

  /** A new account has no postings and no holds. */
  public static Balances zero(Currency currency) {
    Money zero = Money.zero(currency.getCurrencyCode());
    return new Balances(zero, zero);
  }
}
