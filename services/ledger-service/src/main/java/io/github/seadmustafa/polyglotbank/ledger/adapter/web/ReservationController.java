package io.github.seadmustafa.polyglotbank.ledger.adapter.web;

import io.github.seadmustafa.polyglotbank.ledger.application.ReservationService;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import io.github.seadmustafa.polyglotbank.ledger.domain.Reservation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Currency;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payment-service commands for placing and settling account holds.
 *
 * <p>Only callers with the {@code ledger-commands} role (payment-service's client-credentials
 * identity) reach this controller. The customer the transfer belongs to is named in the body and
 * every command checks that the account is theirs, so a customer token can never move money
 * without going through the saga and its fraud check.
 */
@RestController
@RequestMapping("/v1/ledger/reservations")
class ReservationController {

  private final ReservationService reservations;

  ReservationController(ReservationService reservations) {
    this.reservations = reservations;
  }

  record ReserveRequest(
      @NotBlank @Size(max = 64) String ownerSubject,
      @NotNull UUID transferId,
      @NotNull UUID sourceAccountId,
      @NotBlank @Pattern(regexp = "^[0-9]{1,15}(\\.[0-9]{1,4})?$") String amount,
      @NotNull CurrencyCode currency) {}

  record CommitRequest(
      @NotBlank @Size(max = 64) String ownerSubject,
      @NotNull UUID sourceAccountId,
      @NotBlank String destinationIban) {}

  record ReleaseRequest(@NotBlank @Size(max = 64) String ownerSubject, @NotNull UUID sourceAccountId) {}

  enum CurrencyCode {
    TRY,
    EUR
  }

  @PostMapping
  Reservation reserve(@Valid @RequestBody ReserveRequest body) {
    return reservations.reserve(
        body.ownerSubject(),
        body.transferId(),
        body.sourceAccountId(),
        Money.of(body.amount(), body.currency().name()));
  }

  @PostMapping("/{transferId}/commit")
  Reservation commit(
      @PathVariable UUID transferId, @Valid @RequestBody CommitRequest body) {
    return reservations.commit(body.ownerSubject(), transferId, body.sourceAccountId(), body.destinationIban());
  }

  @PostMapping("/{transferId}/release")
  Reservation release(
      @PathVariable UUID transferId, @Valid @RequestBody ReleaseRequest body) {
    return reservations.release(body.ownerSubject(), transferId, body.sourceAccountId());
  }
}
