package io.github.seadmustafa.polyglotbank.ledger.adapter.customer;

import io.github.seadmustafa.polyglotbank.ledger.domain.CustomerDirectory;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Asks the customer service about the caller, relaying the caller's own access token: the
 * customer service authorises the request exactly as if the user had made it, and the ledger
 * needs no extra privileges.
 */
@Component
class HttpCustomerDirectory implements CustomerDirectory {

  private final RestClient http;

  HttpCustomerDirectory(
      RestClient.Builder builder,
      @Value("${polyglot-bank.customer-service.base-url}") String baseUrl,
      @Value("${polyglot-bank.customer-service.connect-timeout:1s}") Duration connectTimeout,
      @Value("${polyglot-bank.customer-service.read-timeout:2s}") Duration readTimeout) {
    JdkClientHttpRequestFactory factory =
        new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connectTimeout).build());
    factory.setReadTimeout(readTimeout);
    this.http = builder.baseUrl(baseUrl).requestFactory(factory).build();
  }

  /** The fields of the customer service's `Customer` schema that the ledger needs. */
  record CustomerResponse(UUID customerId, String kycStatus) {}

  @Override
  public CustomerProfile currentCustomer() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (!(auth instanceof JwtAuthenticationToken jwt)) {
      throw new IllegalStateException("no bearer token in the security context");
    }
    try {
      CustomerResponse body =
          http.get()
              .uri("/v1/me")
              .headers(h -> h.setBearerAuth(jwt.getToken().getTokenValue()))
              .retrieve()
              .body(CustomerResponse.class);
      if (body == null || body.customerId() == null) {
        throw new CustomerDirectoryUnavailableException("empty customer response", null);
      }
      return new CustomerProfile(body.customerId(), "APPROVED".equals(body.kycStatus()));
    } catch (RestClientException e) {
      throw new CustomerDirectoryUnavailableException("customer service call failed", e);
    }
  }
}
