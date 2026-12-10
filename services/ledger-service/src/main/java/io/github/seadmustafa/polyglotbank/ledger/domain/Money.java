package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.Objects;
import java.util.Set;

/**
 * An exact amount of one currency, stored with four decimal places to match {@code NUMERIC(19,4)}.
 *
 * <p>Money never rounds silently: an amount with more precision than the scale is rejected, and
 * arithmetic across currencies is refused. The type is immutable and framework-free, as the
 * hexagonal rules require for the domain package.
 */
public record Money(BigDecimal amount, Currency currency) implements Comparable<Money> {

  /** Decimal places kept for every amount. */
  public static final int SCALE = 4;

  /** Largest magnitude that fits {@code NUMERIC(19,4)}. */
  private static final BigDecimal MAX_ABS = new BigDecimal("999999999999999.9999");

  /** Currencies this bank holds accounts in. */
  private static final Set<String> SUPPORTED = Set.of("TRY", "EUR");

  public Money {
    Objects.requireNonNull(amount, "amount");
    Objects.requireNonNull(currency, "currency");
    if (!SUPPORTED.contains(currency.getCurrencyCode())) {
      throw new IllegalArgumentException("Unsupported currency: " + currency.getCurrencyCode());
    }
    try {
      amount = amount.setScale(SCALE, RoundingMode.UNNECESSARY);
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException(
          "Amount has more than " + SCALE + " decimal places: " + amount.toPlainString(), e);
    }
    if (amount.abs().compareTo(MAX_ABS) > 0) {
      throw new IllegalArgumentException("Amount out of range: " + amount.toPlainString());
    }
  }

  /** Parses a decimal string such as {@code "125.50"}; never accepts floating-point input. */
  public static Money of(String amount, String currencyCode) {
    Objects.requireNonNull(amount, "amount");
    Objects.requireNonNull(currencyCode, "currencyCode");
    final BigDecimal parsed;
    try {
      parsed = new BigDecimal(amount.strip());
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Not a decimal amount: " + amount, e);
    }
    return new Money(parsed, Currency.getInstance(currencyCode));
  }

  public static Money zero(String currencyCode) {
    return new Money(BigDecimal.ZERO, Currency.getInstance(currencyCode));
  }

  public Money plus(Money other) {
    requireSameCurrency(other);
    return new Money(amount.add(other.amount), currency);
  }

  public Money minus(Money other) {
    requireSameCurrency(other);
    return new Money(amount.subtract(other.amount), currency);
  }

  public Money negate() {
    return new Money(amount.negate(), currency);
  }

  public boolean isPositive() {
    return amount.signum() > 0;
  }

  public boolean isNegative() {
    return amount.signum() < 0;
  }

  public boolean isZero() {
    return amount.signum() == 0;
  }

  @Override
  public int compareTo(Money other) {
    requireSameCurrency(other);
    return amount.compareTo(other.amount);
  }

  @Override
  public String toString() {
    return amount.toPlainString() + " " + currency.getCurrencyCode();
  }

  private void requireSameCurrency(Money other) {
    Objects.requireNonNull(other, "other");
    if (!currency.equals(other.currency)) {
      throw new CurrencyMismatchException(currency, other.currency);
    }
  }

  /** Raised when two amounts in different currencies are combined. */
  public static final class CurrencyMismatchException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public CurrencyMismatchException(Currency left, Currency right) {
      super("Currency mismatch: " + left.getCurrencyCode() + " vs " + right.getCurrencyCode());
    }
  }
}
