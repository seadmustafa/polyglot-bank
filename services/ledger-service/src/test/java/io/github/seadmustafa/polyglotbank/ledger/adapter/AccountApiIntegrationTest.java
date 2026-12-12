package io.github.seadmustafa.polyglotbank.ledger.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.seadmustafa.polyglotbank.ledger.domain.CustomerDirectory;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/** Real HTTP layer, security filters, Flyway schema and SQL against PostgreSQL. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AccountApiIntegrationTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

  /** Stands in for the customer service: subjects starting with "pending" are not yet verified. */
  @TestConfiguration
  static class FakeCustomers {
    @Bean
    @Primary
    CustomerDirectory fakeCustomerDirectory() {
      return () -> {
        String sub = SecurityContextHolder.getContext().getAuthentication().getName();
        return new CustomerDirectory.CustomerProfile(
            UUID.nameUUIDFromBytes(sub.getBytes()), !sub.startsWith("pending"));
      };
    }
  }

  @Autowired MockMvc mvc;
  @Autowired JdbcClient jdbc;
  @Autowired JsonMapper json;

  static JwtRequestPostProcessor customer(String subject) {
    return jwt().jwt(j -> j.subject(subject)).authorities(new SimpleGrantedAuthority("ROLE_customer"));
  }

  MvcResult openAccount(String subject, String key, String currency) throws Exception {
    return mvc.perform(
            post("/v1/accounts")
                .with(customer(subject))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"currency\":\"" + currency + "\"}"))
        .andReturn();
  }

  @Test
  void openListAndReadAnAccount() throws Exception {
    MvcResult created = openAccount("alice", "alice-key-00000001", "TRY");
    assertThat(created.getResponse().getStatus()).isEqualTo(201);
    String id = json.readTree(created.getResponse().getContentAsString()).get("accountId").asString();
    assertThat(created.getResponse().getHeader("Location")).isEqualTo("/v1/accounts/" + id);

    mvc.perform(get("/v1/accounts/" + id).with(customer("alice")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.iban").value(matchesPattern("^TR[0-9]{2}00999[0-9]{17}$")))
        .andExpect(jsonPath("$.status").value("ACTIVE"))
        .andExpect(jsonPath("$.availableBalance.amount").value("0.0000"))
        .andExpect(jsonPath("$.availableBalance.currency").value("TRY"))
        .andExpect(jsonPath("$.dailyTransferLimit.amount").value("100000.0000"));

    mvc.perform(get("/v1/accounts").with(customer("alice")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));

    Integer outboxRows =
        jdbc.sql("SELECT count(*) FROM outbox WHERE aggregateid = :id AND type = 'AccountOpened'")
            .param("id", id)
            .query(Integer.class)
            .single();
    assertThat(outboxRows).isEqualTo(1);
  }

  @Test
  void retryIsIdempotentAndKeyReuseIsRefused() throws Exception {
    MvcResult first = openAccount("bob", "bob-key-0000000001", "EUR");
    MvcResult retry = openAccount("bob", "bob-key-0000000001", "EUR");

    assertThat(retry.getResponse().getStatus()).isEqualTo(201);
    assertThat(retry.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
    assertThat(retry.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());

    MvcResult reused = openAccount("bob", "bob-key-0000000001", "TRY");
    assertThat(reused.getResponse().getStatus()).isEqualTo(422);
    assertThat(reused.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
  }

  @Test
  void anotherCustomersAccountIsNotFound() throws Exception {
    MvcResult created = openAccount("carol", "carol-key-00000001", "TRY");
    String id = json.readTree(created.getResponse().getContentAsString()).get("accountId").asString();

    mvc.perform(get("/v1/accounts/" + id).with(customer("mallory"))).andExpect(status().isNotFound());
    mvc.perform(get("/v1/accounts").with(customer("mallory")))
        .andExpect(jsonPath("$.items.length()").value(0));
  }

  @Test
  void unverifiedCustomerCannotOpenAnAccount() throws Exception {
    MvcResult result = openAccount("pending-dave", "dave-key-00000001", "TRY");
    assertThat(result.getResponse().getStatus()).isEqualTo(403);
  }

  @Test
  void badRequestsAreProblems() throws Exception {
    mvc.perform(post("/v1/accounts").with(customer("erin")).contentType(MediaType.APPLICATION_JSON).content("{\"currency\":\"TRY\"}"))
        .andExpect(status().isBadRequest());
    assertThat(openAccount("erin", "short", "TRY").getResponse().getStatus()).isEqualTo(400);
    assertThat(openAccount("erin", "erin-key-00000001", "USD").getResponse().getStatus()).isEqualTo(400);
    mvc.perform(get("/v1/accounts/not-a-uuid").with(customer("erin")))
        .andExpect(status().isBadRequest())
        .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
  }

  @Test
  void securityIsEnforced() throws Exception {
    mvc.perform(get("/v1/accounts")).andExpect(status().isUnauthorized());
    mvc.perform(get("/v1/accounts").with(jwt().jwt(j -> j.subject("x")))).andExpect(status().isForbidden());
    mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk());
    mvc.perform(get("/v1/accounts").with(customer("frank")))
        .andExpect(header().string("X-Content-Type-Options", startsWith("nosniff")));
  }
}
