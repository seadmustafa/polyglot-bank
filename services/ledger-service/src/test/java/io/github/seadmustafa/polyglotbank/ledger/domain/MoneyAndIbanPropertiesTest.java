package io.github.seadmustafa.polyglotbank.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Properties of money and IBANs over generated inputs: hundreds of cases per property from a
 * fixed seed, so a failure names the exact input and reproduces on every run.
 */
class MoneyAndIbanPropertiesTest {
  private static final long SEED = 20261218L;
  private static final int CASES = 500;

  /** Amounts with up to four decimals, small and close to the NUMERIC(19,4) limit. */
  static Stream<String[]> amountPairs() {
    Random random = new Random(SEED);
    return IntStream.range(0, CASES)
        .mapToObj(i -> new String[] {amount(random), amount(random), random.nextBoolean() ? "TRY" : "EUR"});
  }

  private static String amount(Random random) {
    long units = random.nextInt(4) == 0 ? random.nextLong(100_000_000_000_000L) : random.nextLong(10_000);
    return units + "." + String.format("%04d", random.nextInt(10_000));
  }

  @ParameterizedTest(name = "{0} and {1} {2}")
  @MethodSource("amountPairs")
  void addingThenSubtractingGivesBackTheAmountExactly(String a, String b, String currency) {
    Money x = Money.of(a, currency);
    Money y = Money.of(b, currency);
    assertThat(x.plus(y).minus(y)).isEqualTo(x);
    assertThat(x.plus(y)).isEqualTo(y.plus(x));
    assertThat(x.negate().negate()).isEqualTo(x);
    assertThat(x.plus(y).amount().scale()).isEqualTo(Money.SCALE);
    assertThat(x.compareTo(y)).isEqualTo(new BigDecimal(a).compareTo(new BigDecimal(b)));
  }

  static Stream<Long> accountNumbers() {
    Random random = new Random(SEED);
    return Stream.concat(
        Stream.of(1L, 1_000_000_001L, 9_999_999_999_999_999L),
        IntStream.range(0, CASES).mapToObj(i -> 1 + random.nextLong(9_999_999_999_999_999L)));
  }

  @ParameterizedTest
  @MethodSource("accountNumbers")
  void everyAccountNumberGetsAValidTurkishIbanThatASingleTypoBreaks(long accountNumber) {
    String iban = Iban.turkish(accountNumber).value();
    assertThat(iban).hasSize(26).startsWith("TR").contains(Iban.BANK_CODE);
    assertThat(Iban.isValid(iban)).isTrue();
    // ISO 7064 mod 97 detects every single-character substitution. Position and replacement
    // digit are derived from the account number, so each case mistypes a different place.
    int position = 2 + (int) Math.floorMod(accountNumber, (long) (iban.length() - 2));
    char original = iban.charAt(position);
    int shift = 1 + (int) Math.floorMod(accountNumber / 24, 9L);
    char typo = (char) ('0' + (original - '0' + shift) % 10);
    String mistyped = iban.substring(0, position) + typo + iban.substring(position + 1);
    assertThat(Iban.isValid(mistyped)).as("%s mistyped as %s", iban, mistyped).isFalse();
  }
}
