package io.github.seadmustafa.polyglotbank.ledger.adapter.web;

import io.github.seadmustafa.polyglotbank.ledger.application.AccountService;
import io.github.seadmustafa.polyglotbank.ledger.application.AccountService.AccountView;
import io.github.seadmustafa.polyglotbank.ledger.application.AccountService.OpenAccount;
import io.github.seadmustafa.polyglotbank.ledger.application.AccountService.Opened;
import io.github.seadmustafa.polyglotbank.ledger.application.FundingService;
import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** `/v1/accounts`: the caller's own accounts. Another customer's account is simply not found. */
@RestController
@RequestMapping("/v1/accounts")
class AccountController {

  private final AccountService accounts;
  private final FundingService funding;

  private final boolean demoFundingEnabled;
  private final BigDecimal demoFundingMax;

  AccountController(
      AccountService accounts,
      FundingService funding,
      @Value("${polyglot-bank.demo-funding.enabled:false}") boolean demoFundingEnabled,
      @Value("${polyglot-bank.demo-funding.max-amount:10000}") BigDecimal demoFundingMax) {
    this.accounts = accounts;
    this.funding = funding;
    this.demoFundingEnabled = demoFundingEnabled;
    this.demoFundingMax = demoFundingMax;
  }

  /** Request body of POST /v1/accounts. */
  record OpenAccountRequest(@NotNull CurrencyCode currency) {}

  record DepositRequest(
      @NotBlank @Pattern(regexp = "^[0-9]{1,15}(\\.[0-9]{1,4})?$") String amount,
      @NotNull CurrencyCode currency) {}

  /** Currencies the bank offers. */
  enum CurrencyCode {
    TRY,
    EUR
  }

  /** The `Money` schema: decimal string, never a float. */
  record MoneyResponse(String amount, String currency) {
    static MoneyResponse of(Money m) {
      return new MoneyResponse(m.amount().toPlainString(), m.currency().getCurrencyCode());
    }
  }

  /** The `Account` schema of the OpenAPI contract. */
  record AccountResponse(
      UUID accountId,
      String iban,
      String currency,
      String status,
      MoneyResponse availableBalance,
      MoneyResponse bookedBalance,
      MoneyResponse dailyTransferLimit,
      Instant openedAt) {

    static AccountResponse of(Account a, Balances b) {
      return new AccountResponse(
          a.id(),
          a.iban().value(),
          a.currency().getCurrencyCode(),
          a.status().name(),
          MoneyResponse.of(b.available()),
          MoneyResponse.of(b.booked()),
          MoneyResponse.of(a.dailyTransferLimit()),
          a.openedAt());
    }
  }

  /** The list wrapper of GET /v1/accounts. */
  record AccountList(List<AccountResponse> items) {}

  @GetMapping
  AccountList list(JwtAuthenticationToken auth) {
    return new AccountList(
        accounts.list(auth.getName()).stream()
            .map(v -> AccountResponse.of(v.account(), v.balances()))
            .toList());
  }

  @GetMapping("/{accountId}")
  AccountResponse get(JwtAuthenticationToken auth, @PathVariable UUID accountId) {
    AccountView view =
        accounts
            .get(auth.getName(), accountId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such account."));
    return AccountResponse.of(view.account(), view.balances());
  }

  @PostMapping
  ResponseEntity<AccountResponse> open(
      JwtAuthenticationToken auth,
      @RequestHeader("Idempotency-Key") @Pattern(regexp = "^[A-Za-z0-9_-]{16,64}$") String idempotencyKey,
      @Valid @RequestBody OpenAccountRequest body) {
    Opened opened =
        accounts.open(
            new OpenAccount(auth.getName(), Currency.getInstance(body.currency().name()), idempotencyKey));
    AccountResponse response = AccountResponse.of(opened.account(), opened.balances());
    return ResponseEntity.created(URI.create("/v1/accounts/" + opened.account().id()))
        .header("Idempotent-Replayed", Boolean.toString(opened.replayed()))
        .body(response);
  }

  @PostMapping("/{accountId}/deposits")
  ResponseEntity<AccountResponse> deposit(
      JwtAuthenticationToken auth,
      @PathVariable UUID accountId,
      @RequestHeader("Idempotency-Key") @Pattern(regexp = "^[A-Za-z0-9_-]{16,64}$") String idempotencyKey,
      @Valid @RequestBody DepositRequest body) {
    // Test money exists only in local demos; elsewhere the endpoint does not exist.
    if (!demoFundingEnabled) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    if (new BigDecimal(body.amount()).compareTo(demoFundingMax) > 0) {
      throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT);
    }
    var funded =
        funding.fund(
            new FundingService.Fund(
                auth.getName(),
                accountId,
                idempotencyKey,
                Money.of(body.amount(), body.currency().name())));
    return ResponseEntity.created(URI.create("/v1/accounts/" + accountId))
        .header("Idempotent-Replayed", Boolean.toString(funded.replayed()))
        .body(AccountResponse.of(funded.account(), funded.balances()));
  }
}
