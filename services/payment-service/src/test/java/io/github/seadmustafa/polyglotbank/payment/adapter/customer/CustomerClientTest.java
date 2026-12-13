package io.github.seadmustafa.polyglotbank.payment.adapter.customer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServiceUnavailable;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;

import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient.CustomerUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

class CustomerClientTest {

  private static final String CUSTOMER = "http://customer.test";

  private MockRestServiceServer server;
  private CustomerClient customers;

  @BeforeEach
  void setUp() {
    RestClient.Builder builder = RestClient.builder();
    server = MockRestServiceServer.bindTo(builder).build();
    customers = new CustomerClient(builder, CUSTOMER);
  }

  @Test
  void readsTheCustomerWithTheirOwnToken() {
    server
        .expect(requestTo(CUSTOMER + "/v1/me"))
        .andExpect(header("Authorization", "Bearer user-token"))
        .andRespond(
            withSuccess(
                """
                {"customerId":"11111111-1111-4111-8111-111111111111","displayName":"Ada",
                 "email":"ada@example.com","kycStatus":"APPROVED","createdAt":"2026-12-12T10:00:00Z"}
                """,
                MediaType.APPLICATION_JSON));

    assertThat(customers.current("user-token").kycStatus()).isEqualTo("APPROVED");
  }

  @Test
  void serverErrorsAreUnavailableAndClientErrorsPassThrough() {
    server.expect(requestTo(CUSTOMER + "/v1/me")).andRespond(withServiceUnavailable());
    server.expect(requestTo(CUSTOMER + "/v1/me")).andRespond(withUnauthorizedRequest());

    assertThatThrownBy(() -> customers.current("t")).isInstanceOf(CustomerUnavailableException.class);
    assertThatThrownBy(() -> customers.current("t")).isInstanceOf(HttpClientErrorException.class);
  }
}
