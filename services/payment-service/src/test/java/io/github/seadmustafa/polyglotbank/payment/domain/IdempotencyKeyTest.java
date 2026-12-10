package io.github.seadmustafa.polyglotbank.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class IdempotencyKeyTest {

  @Test
  void acceptsAUuid() {
    String uuid = UUID.randomUUID().toString();

    assertThat(IdempotencyKey.parse(uuid).value()).isEqualTo(uuid);
  }

  @Test
  void stripsSurroundingWhitespace() {
    assertThat(IdempotencyKey.parse("  transfer_0000000001  ").value())
        .isEqualTo("transfer_0000000001");
  }

  @Test
  void sameValueMeansSameKey() {
    assertThat(new IdempotencyKey("abcdefgh-12345678")).isEqualTo(new IdempotencyKey("abcdefgh-12345678"));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   "})
  void rejectsMissingHeader(String header) {
    assertThatThrownBy(() -> IdempotencyKey.parse(header))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("required");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "too-short",
        "has spaces in the middle of it",
        "semi;colon-0000000000",
        "<script>alert(1)</script>",
        "x0000000000000000000000000000000000000000000000000000000000000000"
      })
  void rejectsMalformedKeys(String header) {
    assertThatThrownBy(() -> IdempotencyKey.parse(header))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
