package io.github.seadmustafa.polyglotbank.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class IbanTest {

  @Test
  void generatesValidTurkishIbans() {
    Iban iban = Iban.turkish(1_000_000_001L);

    assertThat(iban.value()).isEqualTo("TR970099900000001000000001").hasSize(26);
    assertThat(Iban.isValid(iban.value())).isTrue();
  }

  @Test
  void everyGeneratedIbanPassesTheChecksum() {
    for (long n = 1; n < 5_000; n += 7) {
      assertThat(Iban.isValid(Iban.turkish(n).value())).as("account %d", n).isTrue();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"TR330006100519786457841326", "GB82 WEST 1234 5698 7654 32", "de89370400440532013000"})
  void acceptsPublishedExamples(String iban) {
    assertThat(Iban.isValid(iban)).isTrue();
    assertThat(new Iban(iban).value()).doesNotContain(" ").isUpperCase();
  }

  @ParameterizedTest
  @ValueSource(strings = {"TR330006100519786457841327", "TR33", "", "XX00ABC", "TR33 0006 1005 1978 6457 8413 2X"})
  void rejectsBadChecksumsAndShapes(String iban) {
    assertThat(Iban.isValid(iban)).isFalse();
    assertThatThrownBy(() -> new Iban(iban)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void rejectsOutOfRangeAccountNumbers() {
    assertThatThrownBy(() -> Iban.turkish(0)).isInstanceOf(IllegalArgumentException.class);
    assertThat(Iban.isValid(null)).isFalse();
  }
}
