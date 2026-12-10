package io.github.seadmustafa.polyglotbank.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

  @Test
  void normalisesToFourDecimalPlaces() {
    Money money = Money.of("125.5", "TRY");

    assertThat(money.amount()).isEqualByComparingTo("125.5000");
    assertThat(money.amount().scale()).isEqualTo(Money.SCALE);
    assertThat(money).hasToString("125.5000 TRY");
  }

  @Test
  void equalAmountsWithDifferentInputScalesAreEqual() {
    assertThat(Money.of("10", "EUR")).isEqualTo(Money.of("10.0000", "EUR"));
  }

  @Test
  void rejectsPrecisionBeyondScaleInsteadOfRounding() {
    assertThatThrownBy(() -> Money.of("0.00001", "TRY"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("decimal places");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "abc", "1e", "NaN", "1,000.00"})
  void rejectsNonDecimalInput(String input) {
    assertThatThrownBy(() -> Money.of(input, "TRY")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsUnsupportedCurrency() {
    assertThatThrownBy(() -> Money.of("1", "USD"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("USD");
  }

  @Test
  void rejectsAmountsOutsideStorageRange() {
    assertThatThrownBy(() -> Money.of("1000000000000000", "TRY"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(Money.of("999999999999999.9999", "TRY").isPositive()).isTrue();
  }

  @Test
  void addsAndSubtractsExactly() {
    Money a = Money.of("0.1", "EUR");
    Money b = Money.of("0.2", "EUR");

    assertThat(a.plus(b)).isEqualTo(Money.of("0.3", "EUR"));
    assertThat(a.minus(b)).isEqualTo(Money.of("-0.1", "EUR"));
    assertThat(a.minus(b).isNegative()).isTrue();
    assertThat(a.minus(a).isZero()).isTrue();
    assertThat(a.negate()).isEqualTo(Money.of("-0.1", "EUR"));
  }

  @Test
  void refusesArithmeticAcrossCurrencies() {
    Money lira = Money.of("1", "TRY");
    Money euro = Money.of("1", "EUR");

    assertThatThrownBy(() -> lira.plus(euro)).isInstanceOf(Money.CurrencyMismatchException.class);
    assertThatThrownBy(() -> lira.compareTo(euro))
        .isInstanceOf(Money.CurrencyMismatchException.class);
  }

  @Test
  void comparesWithinCurrency() {
    assertThat(Money.of("2", "TRY")).isGreaterThan(Money.of("1.9999", "TRY"));
    assertThat(Money.zero("TRY").amount()).isEqualByComparingTo(BigDecimal.ZERO);
  }
}
