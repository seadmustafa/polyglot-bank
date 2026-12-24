package io.github.seadmustafa.polyglotbank.payment.adapter.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServiceUnavailable;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withUnauthorizedRequest;
import io.github.seadmustafa.polyglotbank.payment.adapter.security.ServiceTokenProvider;
import io.github.seadmustafa.polyglotbank.payment.domain.HoldStatus;
import io.github.seadmustafa.polyglotbank.payment.domain.LedgerRejectedException;
import io.github.seadmustafa.polyglotbank.payment.domain.LedgerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import io.github.seadmustafa.polyglotbank.payment.domain.TransferState;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

class LedgerClientTest {

  private static final String LEDGER = "http://ledger.test";

  private final Transfer transfer =
      new Transfer(
          UUID.randomUUID(),
          "owner-subject",
          UUID.randomUUID(),
          UUID.randomUUID(),
          "TR970099900000001000000002",
          Money.of("25.50", "TRY"),
          null,
          TransferState.RESERVING,
          null,
          null,
          false,
          Instant.parse("2026-12-13T08:00:00Z"),
          Instant.parse("2026-12-13T08:00:00Z"),
          false);

  private MockRestServiceServer server;
  private ServiceTokenProvider tokens;
  private LedgerClient ledger;

  @BeforeEach
  void setUp() {
    RestClient.Builder builder = RestClient.builder();
    server = MockRestServiceServer.bindTo(builder).build();
    tokens = mock(ServiceTokenProvider.class);
    when(tokens.token()).thenReturn("service-token");
    ledger = new LedgerClient(builder, JsonMapper.builder().build(), tokens, LEDGER);
  }

  private static String status(String value) {
    return "{\"status\":\"" + value + "\"}";
  }

  @Test
  void commandsUseTheServiceTokenAndNameTheOwner() {
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations"))
        .andExpect(method(HttpMethod.POST))
        .andExpect(header("Authorization", "Bearer service-token"))
        .andExpect(jsonPath("$.ownerSubject").value("owner-subject"))
        .andExpect(jsonPath("$.transferId").value(transfer.transferId().toString()))
        .andExpect(jsonPath("$.amount").value(transfer.amount().amount().toPlainString()))
        .andExpect(jsonPath("$.currency").value("TRY"))
        .andRespond(withSuccess(status("ACTIVE"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations/" + transfer.transferId() + "/commit"))
        .andExpect(jsonPath("$.ownerSubject").value("owner-subject"))
        .andExpect(jsonPath("$.destinationIban").value("TR970099900000001000000002"))
        .andRespond(withSuccess(status("COMMITTED"), MediaType.APPLICATION_JSON));
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations/" + transfer.transferId() + "/release"))
        .andExpect(jsonPath("$.sourceAccountId").value(transfer.sourceAccountId().toString()))
        .andRespond(withSuccess(status("RELEASED"), MediaType.APPLICATION_JSON));

    assertThat(ledger.reserve(transfer)).isEqualTo(HoldStatus.ACTIVE);
    assertThat(ledger.commit(transfer)).isEqualTo(HoldStatus.COMMITTED);
    assertThat(ledger.release(transfer)).isEqualTo(HoldStatus.RELEASED);
    server.verify();
  }

  @Test
  void anUnknownHoldStatusIsAnError() {
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations"))
        .andRespond(withSuccess(status("PENDING"), MediaType.APPLICATION_JSON));

    assertThatThrownBy(() -> ledger.reserve(transfer))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("PENDING");
  }

  @Test
  void transientErrorsAreRetriedAndAnExpiredTokenIsDropped() {
    server.expect(requestTo(LEDGER + "/v1/ledger/reservations")).andRespond(withUnauthorizedRequest());
    server.expect(requestTo(LEDGER + "/v1/ledger/reservations")).andRespond(withServiceUnavailable());
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations"))
        .andRespond(withSuccess(status("ACTIVE"), MediaType.APPLICATION_JSON));

    assertThat(ledger.reserve(transfer)).isEqualTo(HoldStatus.ACTIVE);
    verify(tokens).invalidate();
    server.verify();
  }

  @Test
  void anOutageThatOutlastsTheRetriesIsReportedAsUnavailable() {
    server
        .expect(ExpectedCount.times(3), requestTo(LEDGER + "/v1/ledger/reservations"))
        .andRespond(withServiceUnavailable());

    assertThatThrownBy(() -> ledger.reserve(transfer)).isInstanceOf(LedgerUnavailableException.class);
    server.verify();
  }

  @Test
  void refusalsCarryTheProblemCode() {
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations"))
        .andRespond(
            withStatus(HttpStatus.UNPROCESSABLE_CONTENT)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body("{\"status\":422,\"code\":\"INSUFFICIENT_FUNDS\"}"));
    server
        .expect(requestTo(LEDGER + "/v1/ledger/reservations/" + transfer.transferId() + "/commit"))
        .andRespond(withResourceNotFound());

    assertThatThrownBy(() -> ledger.reserve(transfer))
        .isInstanceOfSatisfying(
            LedgerRejectedException.class,
            e -> {
              assertThat(e.status()).isEqualTo(422);
              assertThat(e.code()).isEqualTo("INSUFFICIENT_FUNDS");
            });
    assertThatThrownBy(() -> ledger.commit(transfer))
        .isInstanceOfSatisfying(LedgerRejectedException.class, e -> assertThat(e.code()).isEmpty());
  }

  @Test
  void anEmptyAnswerOrNoServiceTokenMeansUnavailable() {
    server
        .expect(ExpectedCount.once(), requestTo(LEDGER + "/v1/ledger/reservations"))
        .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
    assertThatThrownBy(() -> ledger.reserve(transfer)).isInstanceOf(LedgerUnavailableException.class);

    when(tokens.token())
        .thenThrow(
            new ServiceTokenProvider.ServiceTokenUnavailableException("keycloak down", null));
    assertThatThrownBy(() -> ledger.release(transfer)).isInstanceOf(LedgerUnavailableException.class);
  }
}
