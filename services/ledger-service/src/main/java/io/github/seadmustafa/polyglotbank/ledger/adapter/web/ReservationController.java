package io.github.seadmustafa.polyglotbank.ledger.adapter.web;

import io.github.seadmustafa.polyglotbank.ledger.application.ReservationService;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.Currency;
import java.util.UUID;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Payment-service commands for placing and settling account holds. */
@RestController
@RequestMapping("/v1/ledger/reservations")
class ReservationController {

  private final ReservationService reservations;

  ReservationController(ReservationService reservations) {
    this.reservations = reservations;
  }

  record ReserveRequest(
      @NotNull UUID transferId,
      @NotNull UUID sourceAccountId,
      @NotBlank @Pattern(regexp = "^[0-9]{1,15}(\\.[0-9]{1,4})?$") String amount,
      @NotNull CurrencyCode currency) {}

  record CommitRequest(@NotNull UUID sourceAccountId, @NotBlank String destinationIban) {}

  record ReleaseRequest(@NotNull UUID sourceAccountId) {}

  enum CurrencyCode {
    TRY,
    EUR
  }

  @PostMapping
  ReservationService.Reservation reserve(
      JwtAuthenticationToken auth, @Valid @RequestBody ReserveRequest body) {
    return reservations.reserve(
        auth.getName(),
        body.transferId(),
        body.sourceAccountId(),
        Money.of(body.amount(), body.currency().name()));
  }

  @PostMapping("/{transferId}/commit")
  ReservationService.Reservation commit(
      JwtAuthenticationToken auth,
      @PathVariable UUID transferId,
      @Valid @RequestBody CommitRequest body) {
    return reservations.commit(auth.getName(), transferId, body.sourceAccountId(), body.destinationIban());
  }

  @PostMapping("/{transferId}/release")
  ReservationService.Reservation release(
      JwtAuthenticationToken auth,
      @PathVariable UUID transferId,
      @Valid @RequestBody ReleaseRequest body) {
    return reservations.release(auth.getName(), transferId, body.sourceAccountId());
  }
}
