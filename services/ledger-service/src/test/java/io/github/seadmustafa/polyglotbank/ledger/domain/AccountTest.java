package io.github.seadmustafa.polyglotbank.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccountTest {

  private final Instant now = Instant.parse("2026-12-12T10:00:00Z");

  @Test
  void openingGivesAnActiveAccountWithItsIbanAndDefaultLimit() {
    UUID id = UUID.randomUUID();
    UUID customer = UUID.randomUUID();
    Account a = Account.open(id, "sub", customer, 1_000_000_001L, Currency.getInstance("EUR"), now);

    assertThat(a.status()).isEqualTo(AccountStatus.ACTIVE);
    assertThat(a.iban().value()).startsWith("TR").contains("1000000001");
    assertThat(a.dailyTransferLimit()).isEqualTo(Money.of("5000", "EUR"));
    assertThat(a.opened()).isEqualTo(new AccountEvent.AccountOpened(id, customer, a.iban().value(), "EUR", now));
  }

  @Test
  void limitMustMatchTheAccountCurrency() {
    assertThatThrownBy(
            () ->
                new Account(
                    UUID.randomUUID(),
                    "sub",
                    UUID.randomUUID(),
                    1L,
                    Iban.turkish(1L),
                    Currency.getInstance("TRY"),
                    AccountStatus.ACTIVE,
                    Money.of("10", "EUR"),
                    now))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void newAccountsHaveZeroBalances() {
    Balances b = Balances.zero(Currency.getInstance("TRY"));
    assertThat(b.available().isZero()).isTrue();
    assertThat(b.booked()).isEqualTo(Money.zero("TRY"));
  }
}
