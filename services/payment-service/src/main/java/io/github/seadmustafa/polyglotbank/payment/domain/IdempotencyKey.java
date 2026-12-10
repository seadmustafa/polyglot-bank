package io.github.seadmustafa.polyglotbank.payment.domain;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The client-supplied {@code Idempotency-Key} that makes a retried transfer request safe.
 *
 * <p>The format matches the public API contract: 16 to 64 characters of letters, digits, hyphens
 * or underscores (a UUID fits). Anything else is rejected before it reaches storage or logs.
 */
public record IdempotencyKey(String value) {

  private static final Pattern FORMAT = Pattern.compile("^[A-Za-z0-9_-]{16,64}$");

  public IdempotencyKey {
    Objects.requireNonNull(value, "value");
    if (!FORMAT.matcher(value).matches()) {
      throw new IllegalArgumentException(
          "Idempotency-Key must be 16 to 64 characters of [A-Za-z0-9_-]");
    }
  }

  /** Parses a raw header value; a blank or missing header is a client error. */
  public static IdempotencyKey parse(String header) {
    if (header == null || header.isBlank()) {
      throw new IllegalArgumentException("Idempotency-Key header is required");
    }
    return new IdempotencyKey(header.strip());
  }

  @Override
  public String toString() {
    return value;
  }
}
