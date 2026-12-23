package io.github.seadmustafa.polyglotbank.payment.adapter.customer;

import io.github.seadmustafa.polyglotbank.payment.domain.CustomerDirectory;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerProfile;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerUnavailableException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Component
public class CustomerClient implements CustomerDirectory {

  private final RestClient client;

  public CustomerClient(RestClient.Builder builder, @Value("${polyglot-bank.customer-service.base-url}") String baseUrl) {
    this.client = builder.baseUrl(baseUrl).build();
  }

  @Override
  public CustomerProfile current(String bearerToken) {
    final CustomerProfile profile;
    try {
      profile =
          client
              .get()
              .uri("/v1/me")
              .header("Authorization", "Bearer " + bearerToken)
              .retrieve()
              .body(CustomerProfile.class);
    } catch (ResourceAccessException e) {
      throw new CustomerUnavailableException(e);
    } catch (RestClientResponseException e) {
      int status = e.getStatusCode().value();
      if (status == 408 || status == 429 || status >= 500) {
        throw new CustomerUnavailableException(e);
      }
      throw e;
    }
    if (profile == null) {
      throw new CustomerUnavailableException(null);
    }
    return profile;
  }
}
