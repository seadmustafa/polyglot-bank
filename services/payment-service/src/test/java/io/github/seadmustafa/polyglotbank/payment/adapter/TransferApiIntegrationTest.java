package io.github.seadmustafa.polyglotbank.payment.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import io.github.seadmustafa.polyglotbank.payment.application.TransferRecovery;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerDirectory;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerProfile;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudAssessment;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudDecision;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorer;
import io.github.seadmustafa.polyglotbank.payment.domain.FraudScorerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.HoldStatus;
import io.github.seadmustafa.polyglotbank.payment.domain.Ledger;
import io.github.seadmustafa.polyglotbank.payment.domain.LedgerRejectedException;
import io.github.seadmustafa.polyglotbank.payment.domain.LedgerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "polyglot-bank.saga.recovery.interval=1h")
@AutoConfigureMockMvc
@Testcontainers
class TransferApiIntegrationTest {

  @Container @ServiceConnection
  static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");

  @MockitoBean CustomerDirectory customers;
  @MockitoBean FraudScorer fraud;
  @MockitoBean Ledger ledger;

  @Autowired MockMvc mvc;
  @Autowired JsonMapper json;
  @Autowired JdbcClient jdbc;
  @Autowired TransferRecovery recovery;
  @Autowired RestClient.Builder httpClients;

  @Test
  void transferReplayReturnsTheOriginalResultAndIsOwnerScoped() throws Exception {
    UUID customerId = UUID.randomUUID();
    String idempotencyKey = UUID.randomUUID().toString();
    String subject = "transfer-owner-" + UUID.randomUUID();
    String body = transferBody(UUID.randomUUID().toString(), "125.50");
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class)))
        .thenReturn(
            new FraudAssessment(FraudDecision.APPROVE, 0.1, List.of(), ""));
    when(ledger.reserve(any(Transfer.class))).thenReturn(HoldStatus.ACTIVE);
    when(ledger.commit(any(Transfer.class))).thenReturn(HoldStatus.COMMITTED);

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
    verify(fraud, times(1)).score(any(Transfer.class));
    verify(ledger, times(1)).reserve(any(Transfer.class));
    verify(ledger, times(1)).commit(any(Transfer.class));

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
  void transferEventsCarryTheTraceOfTheRequestThatStartedThem() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "traced-" + UUID.randomUUID();
    String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class)))
        .thenReturn(
            new FraudAssessment(FraudDecision.APPROVE, 0.1, List.of(), ""));
    when(ledger.reserve(any(Transfer.class))).thenReturn(HoldStatus.ACTIVE);
    when(ledger.commit(any(Transfer.class))).thenReturn(HoldStatus.COMMITTED);

    MvcResult created =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01")
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(transferBody(UUID.randomUUID().toString(), "10.00")))
            .andExpect(status().isAccepted())
            .andReturn();
    String transferId = json.readTree(created.getResponse().getContentAsString()).get("transferId").asString();

    var traceparents =
        jdbc.sql("SELECT traceparent FROM outbox WHERE aggregateid = :id")
            .param("id", transferId)
            .query(String.class)
            .list();
    assertThat(traceparents)
        .isNotEmpty()
        .allSatisfy(
            traceparent ->
                assertThat(traceparent)
                    .matches("^00-" + traceId + "-[0-9a-f]{16}-01$")
                    .doesNotContain("00f067aa0ba902b7"));
  }

  @Test
  void commitFailureReleasesTheLedgerHold() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "transfer-failure-" + UUID.randomUUID();
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class)))
        .thenReturn(
            new FraudAssessment(FraudDecision.APPROVE, 0.1, List.of(), ""));
    when(ledger.reserve(any(Transfer.class))).thenReturn(HoldStatus.ACTIVE);
    when(ledger.commit(any(Transfer.class)))
        .thenThrow(new LedgerRejectedException(404, "DESTINATION_UNAVAILABLE", null));
    when(ledger.release(any(Transfer.class))).thenReturn(HoldStatus.RELEASED);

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
    verify(ledger).release(any(Transfer.class));
  }

  @Test
  void fraudFallbackApprovesSmallTransfersAndHoldsLargeOnes() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "fraud-fallback-" + UUID.randomUUID();
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
    when(fraud.score(any(Transfer.class)))
        .thenThrow(new FraudScorerUnavailableException(null));
    when(ledger.reserve(any(Transfer.class))).thenReturn(HoldStatus.ACTIVE);
    when(ledger.commit(any(Transfer.class))).thenReturn(HoldStatus.COMMITTED);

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
    verify(ledger).reserve(any(Transfer.class));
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

  @Test
  void aTransferStalledByALedgerOutageIsFinishedByRecovery() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "recovery-" + UUID.randomUUID();
    approvedCustomer(customerId);
    approvingScorer(customerId);
    when(ledger.reserve(any(Transfer.class))).thenThrow(new LedgerUnavailableException("ledger down"));

    MvcResult accepted =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(transferBody(UUID.randomUUID().toString(), "40.00")))
            .andExpect(status().isAccepted())
            .andReturn();
    var body = json.readTree(accepted.getResponse().getContentAsString());
    assertThat(body.get("state").asString()).isEqualTo("RESERVING");
    UUID transferId = UUID.fromString(body.get("transferId").asString());

    // A fresh in-flight transfer is left alone: its request may still be running.
    recovery.recoverStale();
    assertThat(stateOf(transferId)).isEqualTo("RESERVING");

    // The ledger is back and the transfer has not moved for a while.
    org.mockito.Mockito.reset(ledger);
    when(ledger.reserve(any(Transfer.class))).thenReturn(HoldStatus.ACTIVE);
    when(ledger.commit(any(Transfer.class))).thenReturn(HoldStatus.COMMITTED);
    jdbc.sql("UPDATE transfers SET updated_at = updated_at - INTERVAL '5 minutes' WHERE id = :id")
        .param("id", transferId)
        .update();

    assertThat(recovery.recoverStale()).isPositive();
    assertThat(stateOf(transferId)).isEqualTo("COMPLETED");
    verify(ledger, times(1)).reserve(any(Transfer.class));
    verify(ledger, times(1)).commit(any(Transfer.class));
  }

  @Test
  void analystsDecideHeldTransfersAndCustomersCannot() throws Exception {
    UUID customerId = UUID.randomUUID();
    String subject = "review-" + UUID.randomUUID();
    approvedCustomer(customerId);
    when(fraud.score(any(Transfer.class)))
        .thenReturn(
            new FraudAssessment(FraudDecision.REVIEW, 0.72, List.of("NEW_PAYEE_HIGH_AMOUNT"), "rules-1"));
    when(ledger.reserve(any(Transfer.class))).thenReturn(HoldStatus.ACTIVE);
    when(ledger.commit(any(Transfer.class))).thenReturn(HoldStatus.COMMITTED);

    UUID approved = heldTransfer(subject);
    UUID rejected = heldTransfer(subject);

    MvcResult pending =
        mvc.perform(get("/v1/fraud/reviews").with(analyst())).andExpect(status().isOk()).andReturn();
    String pendingJson = pending.getResponse().getContentAsString();
    assertThat(pendingJson).contains(approved.toString(), rejected.toString(), "NEW_PAYEE_HIGH_AMOUNT");
    mvc.perform(get("/v1/fraud/reviews").with(customer(subject))).andExpect(status().isForbidden());
    mvc.perform(
            post("/v1/fraud/reviews/" + approved + "/decision")
                .with(customer(subject))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\",\"note\":\"approve my own\"}"))
        .andExpect(status().isForbidden());

    mvc.perform(
            post("/v1/fraud/reviews/" + approved + "/decision")
                .with(analyst())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\",\"note\":\"Known payee, confirmed by phone\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.decision").value("APPROVE"))
        .andExpect(jsonPath("$.decidedBy").value(ANALYST));
    assertThat(stateOf(approved)).isEqualTo("COMPLETED");

    mvc.perform(
            post("/v1/fraud/reviews/" + rejected + "/decision")
                .with(analyst())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"REJECT\",\"note\":\"Mule account pattern\"}"))
        .andExpect(status().isOk());
    mvc.perform(get("/v1/transfers/" + rejected).with(customer(subject)))
        .andExpect(jsonPath("$.state").value("REJECTED"))
        .andExpect(jsonPath("$.failureReason").value("REVIEW_REJECTED"));

    // A decision is final.
    mvc.perform(
            post("/v1/fraud/reviews/" + rejected + "/decision")
                .with(analyst())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\",\"note\":\"changed my mind\"}"))
        .andExpect(status().isConflict());
    mvc.perform(
            post("/v1/fraud/reviews/" + UUID.randomUUID() + "/decision")
                .with(analyst())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"APPROVE\",\"note\":\"no such transfer\"}"))
        .andExpect(status().isNotFound());
    verify(ledger, times(1)).reserve(any(Transfer.class));
  }

  private UUID heldTransfer(String subject) throws Exception {
    MvcResult held =
        mvc.perform(
                post("/v1/transfers")
                    .with(customer(subject))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(transferBody(UUID.randomUUID().toString(), "900.00")))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.state").value("HELD_FOR_REVIEW"))
            .andReturn();
    return UUID.fromString(json.readTree(held.getResponse().getContentAsString()).get("transferId").asString());
  }

  private void approvedCustomer(UUID customerId) {
    when(customers.current(anyString()))
        .thenReturn(new CustomerProfile(customerId, "Test Customer", "test@example.invalid", "APPROVED", Instant.now()));
  }

  private void approvingScorer(UUID customerId) {
    when(fraud.score(any(Transfer.class)))
        .thenReturn(
            new FraudAssessment(FraudDecision.APPROVE, 0.1, List.of(), ""));
  }

  /** A dependency that accepts the connection and then hangs must not hold a request for ever. */
  @Test
  void callsToADependencyThatNeverAnswersTimeOut() throws Exception {
    try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
      RestClient client =
          httpClients.baseUrl("http://127.0.0.1:" + silent.getLocalPort()).build();

      assertTimeoutPreemptively(
          Duration.ofSeconds(8),
          () ->
              assertThatThrownBy(() -> client.get().uri("/").retrieve().toBodilessEntity())
                  .isInstanceOf(ResourceAccessException.class));
    }
  }

  private String stateOf(UUID transferId) {
    return jdbc.sql("SELECT state FROM transfers WHERE id = :id").param("id", transferId).query(String.class).single();
  }

  private static final String ANALYST = "5b0d3c1e-6a8f-4f4e-9a52-0c8d3e2b7a11";

  private static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor
      analyst() {
    return jwt().jwt(j -> j.subject(ANALYST)).authorities(new SimpleGrantedAuthority("ROLE_analyst"));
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
