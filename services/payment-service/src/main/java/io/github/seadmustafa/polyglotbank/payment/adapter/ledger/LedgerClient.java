package io.github.seadmustafa.polyglotbank.payment.adapter.ledger;

import io.github.seadmustafa.polyglotbank.payment.adapter.security.ServiceTokenProvider;
import io.github.seadmustafa.polyglotbank.payment.adapter.security.ServiceTokenProvider.ServiceTokenUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService.Transfer;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Sends hold commands to the ledger as payment-service (client-credentials token), naming the
 * customer who owns the transfer. Every command is idempotent per transfer id, so the saga may
 * repeat one safely after a timeout or a restart.
 */
@Component
public class LedgerClient {

  private final RestClient client;
  private final JsonMapper json;
  private final ServiceTokenProvider tokens;

  public LedgerClient(
      RestClient.Builder builder,
      JsonMapper json,
      ServiceTokenProvider tokens,
      @Value("${polyglot-bank.ledger-service.base-url}") String baseUrl) {
    this.client = builder.baseUrl(baseUrl).build();
    this.json = json;
    this.tokens = tokens;
  }

  public Reservation reserve(Transfer transfer) {
    return call(
        () ->
            client
                .post()
                .uri("/v1/ledger/reservations")
                .header("Authorization", "Bearer " + tokens.token())
                .body(
                    new ReserveRequest(
                        transfer.ownerSubject(),
                        transfer.transferId(),
                        transfer.sourceAccountId(),
                        transfer.amount().amount().toPlainString(),
                        transfer.amount().currency().getCurrencyCode()))
                .retrieve()
                .body(JsonNode.class));
  }

  public Reservation commit(Transfer transfer) {
    return call(
        () ->
            client
                .post()
                .uri("/v1/ledger/reservations/{transferId}/commit", transfer.transferId())
                .header("Authorization", "Bearer " + tokens.token())
                .body(
                    new CommitRequest(
                        transfer.ownerSubject(), transfer.sourceAccountId(), transfer.destinationIban()))
                .retrieve()
                .body(JsonNode.class));
  }

  public Reservation release(Transfer transfer) {
    return call(
        () ->
            client
                .post()
                .uri("/v1/ledger/reservations/{transferId}/release", transfer.transferId())
                .header("Authorization", "Bearer " + tokens.token())
                .body(new ReleaseRequest(transfer.ownerSubject(), transfer.sourceAccountId()))
                .retrieve()
                .body(JsonNode.class));
  }

  private Reservation call(Supplier<JsonNode> request) {
    for (int attempt = 1; attempt <= 3; attempt++) {
      try {
        JsonNode response = request.get();
        if (response == null || !response.hasNonNull("status")) {
          throw new LedgerUnavailableException("ledger returned an empty response");
        }
        return new Reservation(response.get("status").asString());
      } catch (ServiceTokenUnavailableException e) {
        throw new LedgerUnavailableException("no service token for the ledger", e);
      } catch (RestClientResponseException e) {
        int responseStatus = e.getStatusCode().value();
        if (responseStatus == 401) {
          tokens.invalidate();
        }
        if (isTransient(responseStatus)) {
          if (attempt == 3) {
            throw new LedgerUnavailableException("ledger returned a transient error after retries", e);
          }
          pauseBeforeRetry(attempt);
        } else {
          throw new LedgerRejectedException(responseStatus, problemCode(e.getResponseBodyAsString()), e);
        }
      } catch (ResourceAccessException e) {
        if (attempt == 3) {
          throw new LedgerUnavailableException("ledger did not respond after retries", e);
        }
        pauseBeforeRetry(attempt);
      }
    }
    throw new IllegalStateException("ledger retry loop ended unexpectedly");
  }

  private static boolean isTransient(int status) {
    return status == 401 || status == 408 || status == 429 || status >= 500;
  }

  private static void pauseBeforeRetry(int attempt) {
    try {
      Thread.sleep(25L * attempt);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new LedgerUnavailableException("ledger retry was interrupted", interrupted);
    }
  }

  private String problemCode(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }
    try {
      var tree = json.readTree(body);
      return tree != null && tree.hasNonNull("code") ? tree.get("code").stringValue() : "";
    } catch (JacksonException e) {
      return "";
    }
  }

  public record Reservation(String status) {}

  private record ReserveRequest(
      String ownerSubject, UUID transferId, UUID sourceAccountId, String amount, String currency) {}

  private record CommitRequest(String ownerSubject, UUID sourceAccountId, String destinationIban) {}

  private record ReleaseRequest(String ownerSubject, UUID sourceAccountId) {}

  public static class LedgerCommandException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    LedgerCommandException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static final class LedgerUnavailableException extends LedgerCommandException {
    private static final long serialVersionUID = 1L;

    public LedgerUnavailableException(String message) {
      super(message, null);
    }

    public LedgerUnavailableException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static final class LedgerRejectedException extends LedgerCommandException {
    private static final long serialVersionUID = 1L;
    private final int status;
    private final String code;

    public LedgerRejectedException(int status, String code, Throwable cause) {
      super("ledger rejected a transfer command", cause);
      this.status = status;
      this.code = code;
    }

    public int status() {
      return status;
    }

    public String code() {
      return code;
    }
  }
}
