package io.github.seadmustafa.polyglotbank.payment.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.seadmustafa.polyglotbank.fraud.v1.Decision;
import io.github.seadmustafa.polyglotbank.fraud.v1.ScoreTransferResponse;
import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient.CustomerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.adapter.customer.CustomerClient.CustomerProfile;
import io.github.seadmustafa.polyglotbank.payment.adapter.fraud.FraudScorerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.LedgerRejectedException;
import io.github.seadmustafa.polyglotbank.payment.adapter.ledger.LedgerClient.Reservation;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.Transfer;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class TransferApiIntegrationTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

  @MockitoBean CustomerClient customers;
  @MockitoBean FraudScorerClient fraud;
  @MockitoBean LedgerClient ledger;

  @Autowired MockMvc mvc;
  @Autowired JsonMapper json;
  @Autowired JdbcClient jdbc;

  @Test
  void transferReplayReturnsTheOriginalResultAndIsOwnerScoped() throws Exception {
    UUID customerId = UUID.randomUUID();
    String idempotencyKey = UUID.randomUUID().toString();
    String subject = "transfer-owner-" + UUID.randomUUID();
    String body = transferBody(UUID.randomUUID().toString(), "125.50");
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class), eq(customerId)))
        .thenReturn(
            ScoreTransferResponse.newBuilder()
                .setDecision(Decision.DECISION_APPROVE)
                .setScore(0.1)
                .build());
    when(ledger.reserve(anyString(), any(Transfer.class))).thenReturn(new Reservation("ACTIVE"));
    when(ledger.commit(anyString(), any(Transfer.class))).thenReturn(new Reservation("COMMITTED"));

    MvcResult first =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().isAccepted())
            .andReturn();
    assertThat(first.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("false");
    when(customers.current(anyString())).thenThrow(new IllegalStateException("customer service unavailable"));

    MvcResult replay =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().isAccepted())
            .andReturn();

    assertThat(replay.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
    assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
    verify(customers, times(1)).current(anyString());
    verify(fraud, times(1)).score(any(Transfer.class), eq(customerId));
    verify(ledger, times(1)).reserve(anyString(), any(Transfer.class));
    verify(ledger, times(1)).commit(anyString(), any(Transfer.class));

    String transferId = json.readTree(replay.getResponse().getContentAsString()).get("transferId").asString();
    mvc.perform(get("/v1/transfers/" + transferId).with(customer(subject))).andExpect(status().isOk());
    mvc.perform(get("/v1/transfers/" + transferId).with(customer("another-customer")))
        .andExpect(status().isNotFound());
    mvc.perform(get("/v1/transfers").with(customer(subject)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));
    mvc.perform(get("/v1/transfers").with(customer("another-customer")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
    mvc.perform(get("/v1/transfers?limit=0").with(customer(subject))).andExpect(status().isBadRequest());

    mvc.perform(
            post("/v1/transfers")
                .with(customer(subject))
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(transferBody(json.readTree(body).get("sourceAccountId").asString(), "200.00")))
        .andExpect(status().isUnprocessableContent());
  }

  @Test
  void commitFailureReleasesTheLedgerHold() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "transfer-failure-" + UUID.randomUUID();
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class), eq(customerId)))
        .thenReturn(
            ScoreTransferResponse.newBuilder()
                .setDecision(Decision.DECISION_APPROVE)
                .setScore(0.1)
                .build());
    when(ledger.reserve(anyString(), any(Transfer.class))).thenReturn(new Reservation("ACTIVE"));
    when(ledger.commit(anyString(), any(Transfer.class)))
        .thenThrow(new LedgerRejectedException(404, "DESTINATION_UNAVAILABLE", null));
    when(ledger.release(anyString(), any(Transfer.class))).thenReturn(new Reservation("RELEASED"));

    MvcResult result =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(transferBody(UUID.randomUUID().toString(), "125.50")))
            .andExpect(status().isAccepted())
            .andReturn();

    assertThat(json.readTree(result.getResponse().getContentAsString()).get("state").asString())
        .isEqualTo("FAILED");
    assertThat(json.readTree(result.getResponse().getContentAsString()).get("failureReason").asString())
        .isEqualTo("DESTINATION_UNAVAILABLE");
    verify(ledger).release(anyString(), any(Transfer.class));
  }

  @Test
  void fraudFallbackApprovesSmallTransfersAndHoldsLargeOnes() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "fraud-fallback-" + UUID.randomUUID();
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class), eq(customerId)))
        .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    when(ledger.reserve(anyString(), any(Transfer.class))).thenReturn(new Reservation("ACTIVE"));
    when(ledger.commit(anyString(), any(Transfer.class))).thenReturn(new Reservation("COMMITTED"));

    MvcResult small =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(transferBody(UUID.randomUUID().toString(), "50.00")))
            .andExpect(status().isAccepted())
            .andReturn();
    var smallBody = json.readTree(small.getResponse().getContentAsString());
    assertThat(smallBody.get("state").asString()).isEqualTo("COMPLETED");
    UUID smallTransferId = UUID.fromString(smallBody.get("transferId").asString());
    Boolean fallbackRecorded =
        jdbc.sql("SELECT fraud_fallback FROM transfers WHERE id = :id")
            .param("id", smallTransferId)
            .query(Boolean.class)
            .single();
    assertThat(fallbackRecorded).isTrue();

    MvcResult large =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(transferBody(UUID.randomUUID().toString(), "1001.00")))
            .andExpect(status().isAccepted())
            .andReturn();
    assertThat(json.readTree(large.getResponse().getContentAsString()).get("state").asString())
        .isEqualTo("HELD_FOR_REVIEW");
    verify(ledger).reserve(anyString(), any(Transfer.class));
  }

  @Test
  void unavailableCustomerServiceDoesNotStartATransfer() throws Exception {
    String key = UUID.randomUUID().toString();
    when(customers.current(anyString())).thenThrow(new CustomerUnavailableException(null));

    mvc.perform(
            post("/v1/transfers")
                .with(customer("customer-service-down"))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(transferBody(UUID.randomUUID().toString(), "25.00")))
        .andExpect(status().isServiceUnavailable());

    Integer transfers =
        jdbc.sql("SELECT count(*) FROM transfers WHERE owner_subject = :owner")
            .param("owner", "customer-service-down")
            .query(Integer.class)
            .single();
    assertThat(transfers).isZero();
  }

  private static String transferBody(String sourceAccountId, String amount) {
    return """
        {"sourceAccountId":"%s","destinationIban":"TR000000000000000000000000","amount":{"amount":"%s","currency":"TRY"}}
        """
        .formatted(sourceAccountId, amount);
  }

  private static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor
      customer(String subject) {
    return jwt().jwt(j -> j.subject(subject)).authorities(new SimpleGrantedAuthority("ROLE_customer"));
  }
}
