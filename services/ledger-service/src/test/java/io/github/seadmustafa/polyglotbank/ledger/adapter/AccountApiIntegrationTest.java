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
import io.github.seadmustafa.polyglotbank.ledger.application.ReservationService;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
@SpringBootTest(properties = "polyglot-bank.demo-funding.enabled=true")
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
  @Autowired ReservationService reservations;

  static JwtRequestPostProcessor customer(String subject) {
    return jwt().jwt(j -> j.subject(subject)).authorities(new SimpleGrantedAuthority("ROLE_customer"));
  }

  /** payment-service's client-credentials identity. */
  static JwtRequestPostProcessor paymentService() {
    return jwt()
        .jwt(j -> j.subject("service-account-pb-payment"))
        .authorities(new SimpleGrantedAuthority("ROLE_ledger-commands"));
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
  void outboxEventsCarryTheTraceOfTheRequestThatWroteThem() throws Exception {
    String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
    MvcResult created =
        mvc.perform(
                post("/v1/accounts")
                    .with(customer("tracy"))
                    .header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01")
                    .header("Idempotency-Key", "tracy-key-0000000001")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"currency\":\"TRY\"}"))
            .andReturn();
    assertThat(created.getResponse().getStatus()).isEqualTo(201);
    String id = json.readTree(created.getResponse().getContentAsString()).get("accountId").asString();

    String traceparent =
        jdbc.sql("SELECT traceparent FROM outbox WHERE aggregateid = :id AND type = 'AccountOpened'")
            .param("id", id)
            .query(String.class)
            .single();
    // Same trace, and a span of this service (not the caller's) as the parent of the consumer.
    assertThat(traceparent)
        .matches("^00-" + traceId + "-[0-9a-f]{16}-01$")
        .doesNotContain("00f067aa0ba902b7");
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
  void depositsAreBalancedIdempotentAndOwnerScoped() throws Exception {
    MvcResult created = openAccount("depositor", "depositor-key-000001", "TRY");
    String id = json.readTree(created.getResponse().getContentAsString()).get("accountId").asString();
    String key = "deposit-key-000001";

    mvc.perform(
            post("/v1/accounts/" + id + "/deposits")
                .with(customer("depositor"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"125.5000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.availableBalance.amount").value("125.5000"))
        .andExpect(jsonPath("$.bookedBalance.amount").value("125.5000"))
        .andExpect(header().string("Idempotent-Replayed", "false"));

    mvc.perform(
            post("/v1/accounts/" + id + "/deposits")
                .with(customer("depositor"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"125.5000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.availableBalance.amount").value("125.5000"))
        .andExpect(header().string("Idempotent-Replayed", "true"));

    mvc.perform(
            post("/v1/accounts/" + id + "/deposits")
                .with(customer("depositor"))
                .header("Idempotency-Key", "deposit-key-000002")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"200.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.availableBalance.amount").value("325.5000"));

    mvc.perform(
            post("/v1/accounts/" + id + "/deposits")
                .with(customer("depositor"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"125.5000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.availableBalance.amount").value("125.5000"))
        .andExpect(header().string("Idempotent-Replayed", "true"));

    mvc.perform(
            post("/v1/accounts/" + id + "/deposits")
                .with(customer("depositor"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"200.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isUnprocessableContent());

    mvc.perform(
            post("/v1/accounts/" + id + "/deposits")
                .with(customer("mallory"))
                .header("Idempotency-Key", "mallory-key-00001")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"200.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isNotFound());

    Integer postings =
        jdbc.sql(
                """
                SELECT count(*) FROM journal_postings p
                JOIN journal_transactions j ON j.id = p.journal_id
                WHERE j.kind = 'DEPOSIT' AND j.reference LIKE 'deposit:depositor:%'
                """)
            .query(Integer.class)
            .single();
    assertThat(postings).isEqualTo(4);
    Integer unbalancedJournals =
        jdbc.sql(
                """
                SELECT count(*) FROM (
                  SELECT journal_id
                  FROM journal_postings
                  GROUP BY journal_id
                  HAVING SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE 0 END)
                       <> SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END)
                ) unbalanced
                """)
            .query(Integer.class)
            .single();
    assertThat(unbalancedJournals).isZero();
  }

  @Test
  void reservationsCommitOrReleaseWithoutChangingMoneyTwice() throws Exception {
    MvcResult sourceCreated = openAccount("transfer-user", "transfer-source-key-001", "TRY");
    MvcResult destinationCreated = openAccount("transfer-user", "transfer-dest-key-0001", "TRY");
    var source = json.readTree(sourceCreated.getResponse().getContentAsString());
    var destination = json.readTree(destinationCreated.getResponse().getContentAsString());
    String sourceId = source.get("accountId").asString();
    String destinationIban = destination.get("iban").asString();
    mvc.perform(
            post("/v1/accounts/" + sourceId + "/deposits")
                .with(customer("transfer-user"))
                .header("Idempotency-Key", "transfer-deposit-key-01")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"50.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isCreated());

    UUID transferId = UUID.randomUUID();
    mvc.perform(
            post("/v1/ledger/reservations")
                .with(paymentService())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerSubject\":\"transfer-user\",\"transferId\":\""
                        + transferId
                        + "\",\"sourceAccountId\":\""
                        + sourceId
                        + "\",\"amount\":\"30.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    mvc.perform(get("/v1/accounts/" + sourceId).with(customer("transfer-user")))
        .andExpect(jsonPath("$.availableBalance.amount").value("20.0000"))
        .andExpect(jsonPath("$.bookedBalance.amount").value("50.0000"));

    mvc.perform(
            post("/v1/ledger/reservations/" + transferId + "/commit")
                .with(paymentService())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerSubject\":\"transfer-user\",\"sourceAccountId\":\""
                        + sourceId
                        + "\",\"destinationIban\":\""
                        + destinationIban
                        + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMMITTED"));
    mvc.perform(get("/v1/accounts/" + sourceId).with(customer("transfer-user")))
        .andExpect(jsonPath("$.availableBalance.amount").value("20.0000"))
        .andExpect(jsonPath("$.bookedBalance.amount").value("20.0000"));
    mvc.perform(get("/v1/accounts/" + destination.get("accountId").asString()).with(customer("transfer-user")))
        .andExpect(jsonPath("$.availableBalance.amount").value("30.0000"));

    // The read side (insights-service) rebuilds balances from these events alone, so every event
    // that moves or holds money carries its amount (Avro contracts FundsReserved, ReservationCommitted).
    var reserved = json.readTree(outboxPayload("FundsReserved", transferId));
    assertThat(reserved.get("sourceAccountId").asString()).isEqualTo(sourceId);
    assertThat(reserved.get("amount").asString()).isEqualTo("30.0000");
    assertThat(reserved.get("currency").asString()).isEqualTo("TRY");
    var committed = json.readTree(outboxPayload("ReservationCommitted", transferId));
    assertThat(committed.get("destinationAccountId").asString())
        .isEqualTo(destination.get("accountId").asString());
    assertThat(committed.get("amount").asString()).isEqualTo("30.0000");
    assertThat(committed.get("currency").asString()).isEqualTo("TRY");

    UUID releaseId = UUID.randomUUID();
    mvc.perform(
            post("/v1/ledger/reservations")
                .with(paymentService())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerSubject\":\"transfer-user\",\"transferId\":\""
                        + releaseId
                        + "\",\"sourceAccountId\":\""
                        + sourceId
                        + "\",\"amount\":\"10.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isOk());
    mvc.perform(
            post("/v1/ledger/reservations/" + releaseId + "/release")
                .with(paymentService())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"ownerSubject\":\"transfer-user\",\"sourceAccountId\":\"" + sourceId + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RELEASED"));
    mvc.perform(get("/v1/accounts/" + sourceId).with(customer("transfer-user")))
        .andExpect(jsonPath("$.availableBalance.amount").value("20.0000"));

    // The service identity still has to name the account's real owner.
    mvc.perform(
            post("/v1/ledger/reservations")
                .with(paymentService())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"ownerSubject\":\"mallory\",\"transferId\":\""
                        + UUID.randomUUID()
                        + "\",\"sourceAccountId\":\""
                        + sourceId
                        + "\",\"amount\":\"1.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isNotFound());

    Integer unbalancedJournals =
        jdbc.sql(
                """
                SELECT count(*) FROM (
                  SELECT journal_id
                  FROM journal_postings
                  GROUP BY journal_id
                  HAVING SUM(CASE WHEN direction = 'DEBIT' THEN amount ELSE 0 END)
                       <> SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END)
                ) unbalanced
                """)
            .query(Integer.class)
            .single();
    assertThat(unbalancedJournals).isZero();
  }

  private String outboxPayload(String type, UUID transferId) {
    return jdbc.sql(
            """
            SELECT payload::text FROM outbox
            WHERE type = :type AND payload ->> 'transferId' = :transfer
            """)
        .param("type", type)
        .param("transfer", transferId.toString())
        .query(String.class)
        .single();
  }

  @Test
  void concurrentReservationsNeverOverdrawAnAccountOrDeadlock() throws Exception {
    MvcResult created = openAccount("concurrent-user", "concurrent-open-key-01", "TRY");
    String accountId = json.readTree(created.getResponse().getContentAsString()).get("accountId").asString();
    mvc.perform(
            post("/v1/accounts/" + accountId + "/deposits")
                .with(customer("concurrent-user"))
                .header("Idempotency-Key", "concurrent-deposit-key-01")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amount\":\"100.0000\",\"currency\":\"TRY\"}"))
        .andExpect(status().isCreated());

    int contenderCount = 12;
    var ready = new CountDownLatch(contenderCount);
    var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(12);
    List<java.util.concurrent.Future<Boolean>> attempts = new ArrayList<>();
    for (int i = 0; i < contenderCount; i++) {
      UUID transferId = UUID.randomUUID();
      attempts.add(
          pool.submit(
              () -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) {
                  throw new IllegalStateException("reservation test did not start");
                }
                try {
                  reservations.reserve(
                      "concurrent-user",
                      transferId,
                      UUID.fromString(accountId),
                      Money.of("10.0000", "TRY"));
                  return true;
                } catch (ReservationService.InsufficientFundsException expected) {
                  return false;
                }
              }));
    }

    try {
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      long accepted = 0;
      for (var attempt : attempts) {
        if (attempt.get(10, TimeUnit.SECONDS)) {
          accepted++;
        }
      }
      assertThat(accepted).isEqualTo(10);
    } finally {
      pool.shutdownNow();
      assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    mvc.perform(get("/v1/accounts/" + accountId).with(customer("concurrent-user")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.availableBalance.amount").value("0.0000"))
        .andExpect(jsonPath("$.bookedBalance.amount").value("100.0000"));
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
    String hold =
        "{\"ownerSubject\":\"frank\",\"transferId\":\""
            + UUID.randomUUID()
            + "\",\"sourceAccountId\":\""
            + UUID.randomUUID()
            + "\",\"amount\":\"1.00\",\"currency\":\"TRY\"}";
    mvc.perform(
            post("/v1/ledger/reservations")
                .with(customer("frank"))
                .contentType(MediaType.APPLICATION_JSON)
                .content(hold))
        .andExpect(status().isForbidden());
    mvc.perform(get("/v1/accounts").with(paymentService())).andExpect(status().isForbidden());
    mvc.perform(get("/v1/accounts").with(customer("frank")))
        .andExpect(header().string("X-Content-Type-Options", startsWith("nosniff")));
  }
}
