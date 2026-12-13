package io.github.seadmustafa.polyglotbank.payment.adapter.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import io.github.seadmustafa.polyglotbank.payment.adapter.security.ServiceTokenProvider.ServiceTokenUnavailableException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class ServiceTokenProviderTest {

  private static final String TOKEN_URI = "http://keycloak.test/realms/polyglot-bank/protocol/openid-connect/token";

  /** A clock the test can move forward. */
  private static final class TestClock extends Clock {
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    void advance(Duration by) {
      now = now.plus(by);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private static String tokenResponse(String token) {
    return "{\"access_token\":\"" + token + "\",\"expires_in\":300,\"token_type\":\"Bearer\"}";
  }

  @Test
  void fetchesWithClientCredentialsAndCachesUntilShortlyBeforeExpiry() {
    RestClient.Builder builder = RestClient.builder();
    MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    TestClock clock = new TestClock();
    server
        .expect(ExpectedCount.once(), requestTo(TOKEN_URI))
        .andExpect(method(HttpMethod.POST))
        .andExpect(content().formDataContains(java.util.Map.of("grant_type", "client_credentials", "client_id", "pb-payment")))
        .andRespond(withSuccess(tokenResponse("first"), MediaType.APPLICATION_JSON));
    server
        .expect(ExpectedCount.once(), requestTo(TOKEN_URI))
        .andRespond(withSuccess(tokenResponse("second"), MediaType.APPLICATION_JSON));
    ServiceTokenProvider tokens = new ServiceTokenProvider(builder, clock, TOKEN_URI, "pb-payment", "secret");

    assertThat(tokens.token()).isEqualTo("first");
    clock.advance(Duration.ofSeconds(200));
    assertThat(tokens.token()).isEqualTo("first");
    clock.advance(Duration.ofSeconds(80)); // within 30 s of expiry
    assertThat(tokens.token()).isEqualTo("second");
    server.verify();
  }

  @Test
  void invalidateForcesANewToken() {
    RestClient.Builder builder = RestClient.builder();
    MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    server
        .expect(ExpectedCount.twice(), requestTo(TOKEN_URI))
        .andRespond(withSuccess(tokenResponse("token"), MediaType.APPLICATION_JSON));
    ServiceTokenProvider tokens = new ServiceTokenProvider(builder, new TestClock(), TOKEN_URI, "pb-payment", "secret");

    tokens.token();
    tokens.invalidate();
    tokens.token();
    server.verify();
  }

  @Test
  void failuresAndMissingSecretAreReportedAsUnavailable() {
    RestClient.Builder builder = RestClient.builder();
    MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    server.expect(requestTo(TOKEN_URI)).andRespond(withServerError());
    ServiceTokenProvider tokens = new ServiceTokenProvider(builder, new TestClock(), TOKEN_URI, "pb-payment", "secret");
    assertThatThrownBy(tokens::token).isInstanceOf(ServiceTokenUnavailableException.class);

    ServiceTokenProvider unconfigured =
        new ServiceTokenProvider(RestClient.builder(), new TestClock(), TOKEN_URI, "pb-payment", "");
    assertThatThrownBy(unconfigured::token).isInstanceOf(ServiceTokenUnavailableException.class);
  }
}
