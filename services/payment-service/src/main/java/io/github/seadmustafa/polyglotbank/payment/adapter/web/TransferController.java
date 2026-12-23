package io.github.seadmustafa.polyglotbank.payment.adapter.web;

import io.github.seadmustafa.polyglotbank.payment.domain.Transfer;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.seadmustafa.polyglotbank.payment.application.TransferOrchestrator;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService;
import io.github.seadmustafa.polyglotbank.payment.domain.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Sender-scoped transfer operations. */
@RestController
@RequestMapping("/v1/transfers")
class TransferController {

  private final TransferOrchestrator orchestrator;
  private final TransferService transfers;

  TransferController(TransferOrchestrator orchestrator, TransferService transfers) {
    this.orchestrator = orchestrator;
    this.transfers = transfers;
  }

  record MoneyRequest(
      @NotBlank @Pattern(regexp = "^(0|[1-9][0-9]{0,14})(\\.[0-9]{1,4})?$") String amount,
      @NotNull CurrencyCode currency) {}

  record CreateTransferRequest(
      @NotNull UUID sourceAccountId,
      @NotBlank
          @Size(min = 15, max = 34)
          @Pattern(regexp = "^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$")
          String destinationIban,
      @NotNull @Valid MoneyRequest amount,
      @Size(max = 140) @Pattern(regexp = "^[\\p{L}\\p{N} .,/-]*$") String reference) {}

  enum CurrencyCode {
    TRY,
    EUR
  }

  record MoneyResponse(String amount, String currency) {
    static MoneyResponse of(Money amount) {
      return new MoneyResponse(amount.amount().toPlainString(), amount.currency().getCurrencyCode());
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  record TransferResponse(
      UUID transferId,
      UUID sourceAccountId,
      String destinationIban,
      MoneyResponse amount,
      String reference,
      String state,
      String failureReason,
      Instant createdAt,
      Instant updatedAt) {

    static TransferResponse of(Transfer transfer) {
      return new TransferResponse(
          transfer.transferId(),
          transfer.sourceAccountId(),
          transfer.destinationIban(),
          MoneyResponse.of(transfer.amount()),
          transfer.reference(),
          transfer.state().name(),
          transfer.failureReason(),
          transfer.createdAt(),
          transfer.updatedAt());
    }
  }

  record TransferListResponse(List<TransferResponse> items) {}

  @PostMapping
  ResponseEntity<TransferResponse> create(
      JwtAuthenticationToken auth,
      @RequestHeader("Idempotency-Key") @Pattern(regexp = "^[A-Za-z0-9_-]{16,64}$") String idempotencyKey,
      @Valid @RequestBody CreateTransferRequest body) {
    Transfer transfer =
        orchestrator.submit(
            new TransferOrchestrator.Request(
                auth.getName(),
                body.sourceAccountId(),
                body.destinationIban(),
                Money.of(body.amount().amount(), body.amount().currency().name()),
                body.reference(),
                idempotencyKey),
            auth.getToken().getTokenValue());
    return ResponseEntity.accepted()
        .location(URI.create("/v1/transfers/" + transfer.transferId()))
        .header("Idempotent-Replayed", Boolean.toString(transfer.replayed()))
        .body(TransferResponse.of(transfer));
  }

  @GetMapping("/{transferId}")
  TransferResponse get(JwtAuthenticationToken auth, @PathVariable UUID transferId) {
    return TransferResponse.of(transfers.get(auth.getName(), transferId));
  }

  @GetMapping
  TransferListResponse list(
      JwtAuthenticationToken auth, @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit) {
    return new TransferListResponse(
        transfers.list(auth.getName(), limit).stream().map(TransferResponse::of).toList());
  }
}
