package io.github.seadmustafa.polyglotbank.payment.adapter.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/**
 * payment-service's own identity: a client-credentials access token from Keycloak, cached until
 * shortly before it expires.
 *
 * <p>Ledger hold commands use this token rather than the customer's, so the saga can continue
 * (for example after a restart) when no customer request is in flight, and so a customer token
 * alone can never move money.
 */
@Component
public class ServiceTokenProvider {

  private static final Duration REFRESH_MARGIN = Duration.ofSeconds(30);

  private final RestClient client;
  private final String tokenUri;
  private final String clientId;
  private final String clientSecret;
  private final Clock clock;
  private volatile CachedToken cached;

  public ServiceTokenProvider(
      RestClient.Builder builder,
      Clock clock,
      @Value("${polyglot-bank.service-client.token-uri}") String tokenUri,
      @Value("${polyglot-bank.service-client.client-id}") String clientId,
      @Value("${polyglot-bank.service-client.client-secret:}") String clientSecret) {
    this.client = builder.build();
    this.clock = clock;
    this.tokenUri = tokenUri;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
  }

  /** A valid access token; fetches a new one when the cached token is close to expiry. */
  public String token() {
    CachedToken current = cached;
    if (current != null && clock.instant().isBefore(current.refreshAt())) {
      return current.value();
    }
    synchronized (this) {
      current = cached;
      if (current != null && clock.instant().isBefore(current.refreshAt())) {
        return current.value();
      }
      cached = fetch();
      return cached.value();
    }
  }

  /** Drops the cached token, for example after the ledger answered 401. */
  public void invalidate() {
    cached = null;
  }

  private CachedToken fetch() {
    if (clientSecret.isBlank()) {
      throw new ServiceTokenUnavailableException("service client secret is not configured", null);
    }
    var form = new LinkedMultiValueMap<String, String>();
    form.add("grant_type", "client_credentials");
    form.add("client_id", clientId);
    form.add("client_secret", clientSecret);
    try {
      JsonNode body =
          client
              .post()
              .uri(tokenUri)
              .contentType(MediaType.APPLICATION_FORM_URLENCODED)
              .body(form)
              .retrieve()
              .body(JsonNode.class);
      if (body == null || !body.hasNonNull("access_token")) {
        throw new ServiceTokenUnavailableException("token endpoint returned no access token", null);
      }
      long expiresIn = body.hasNonNull("expires_in") ? body.get("expires_in").asLong() : 60;
      Instant refreshAt = clock.instant().plusSeconds(expiresIn).minus(REFRESH_MARGIN);
      return new CachedToken(body.get("access_token").asString(), refreshAt);
    } catch (RestClientException e) {
      throw new ServiceTokenUnavailableException("token endpoint is unavailable", e);
    }
  }

  private record CachedToken(String value, Instant refreshAt) {}

  public static final class ServiceTokenUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ServiceTokenUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
