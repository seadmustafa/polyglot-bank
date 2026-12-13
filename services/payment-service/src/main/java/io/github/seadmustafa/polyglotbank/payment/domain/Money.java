package io.github.seadmustafa.polyglotbank.payment.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Set;

/** Exact transfer amount, stored at the ledger's four-decimal scale. */
public record Money(BigDecimal amount, Currency currency) {

  private static final Set<String> SUPPORTED = Set.of("TRY", "EUR");

  public Money {
    if (amount == null || currency == null || !SUPPORTED.contains(currency.getCurrencyCode())) {
      throw new IllegalArgumentException("Invalid transfer amount");
    }
    try {
      amount = amount.setScale(4, RoundingMode.UNNECESSARY);
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("Transfer amount has more than 4 decimal places", e);
    }
    if (amount.signum() <= 0 || amount.precision() > 19) {
      throw new IllegalArgumentException("Transfer amount must be positive and fit NUMERIC(19,4)");
    }
  }

  public static Money of(String amount, String currency) {
    return new Money(new BigDecimal(amount), Currency.getInstance(currency));
  }
}
