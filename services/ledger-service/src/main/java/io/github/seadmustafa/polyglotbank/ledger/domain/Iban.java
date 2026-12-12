package io.github.seadmustafa.polyglotbank.ledger.domain;

import java.math.BigInteger;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * An International Bank Account Number, validated with the ISO 13616 mod-97 check.
 *
 * <p>Polyglot Bank issues Turkish IBANs: {@code TR} + 2 check digits + 5-digit bank code + a
 * reserved {@code 0} + a 16-digit account number (26 characters in all).
 */
public record Iban(String value) {

  /** Fictional bank code used for every Polyglot Bank account. */
  public static final String BANK_CODE = "00999";

  private static final Pattern SHAPE = Pattern.compile("^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$");
  private static final BigInteger NINETY_SEVEN = BigInteger.valueOf(97);

  public Iban {
    Objects.requireNonNull(value, "value");
    value = value.replace(" ", "").toUpperCase(Locale.ROOT);
    if (!SHAPE.matcher(value).matches() || !hasValidChecksum(value)) {
      throw new IllegalArgumentException("Not a valid IBAN");
    }
  }

  /** Builds the Turkish IBAN for an account number. */
  public static Iban turkish(long accountNumber) {
    if (accountNumber <= 0 || accountNumber > 9_999_999_999_999_999L) {
      throw new IllegalArgumentException("Account number out of range");
    }
    String bban = BANK_CODE + "0" + String.format(Locale.ROOT, "%016d", accountNumber);
    int check = 98 - mod97(bban + "TR00");
    return new Iban("TR" + String.format(Locale.ROOT, "%02d", check) + bban);
  }

  /** True when the string is a well-formed IBAN with a correct checksum. */
  public static boolean isValid(String candidate) {
    if (candidate == null) {
      return false;
    }
    String normalised = candidate.replace(" ", "").toUpperCase(Locale.ROOT);
    return SHAPE.matcher(normalised).matches() && hasValidChecksum(normalised);
  }

  private static boolean hasValidChecksum(String iban) {
    return mod97(iban.substring(4) + iban.substring(0, 4)) == 1;
  }

  /** Letters count as two digits (A=10 ... Z=35), as ISO 13616 specifies. */
  private static int mod97(String s) {
    StringBuilder digits = new StringBuilder(s.length() * 2);
    for (char c : s.toCharArray()) {
      digits.append(Character.isLetter(c) ? Character.getNumericValue(c) : c - '0');
    }
    return new BigInteger(digits.toString()).mod(NINETY_SEVEN).intValue();
  }

  @Override
  public String toString() {
    return value;
  }
}
