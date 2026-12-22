package io.github.seadmustafa.polyglotbank.ledger.adapter.persistence;

import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus;
import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.Iban;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Plain SQL through JdbcClient; every query filters by owner. */
@Repository
class JdbcAccountRepository implements AccountRepository {

  private static final String COLUMNS =
      "id, owner_subject, customer_id, account_number, iban, currency, status, daily_transfer_limit, opened_at";

  private final JdbcClient jdbc;

  JdbcAccountRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public long nextAccountNumber() {
    return jdbc.sql("SELECT nextval('account_number_seq')").query(Long.class).single();
  }

  @Override
  public void insert(Account a) {
    jdbc.sql(
            """
            INSERT INTO accounts (id, owner_subject, customer_id, account_number, iban, currency,
                                  status, daily_transfer_limit, opened_at)
            VALUES (:id, :owner, :customerId, :number, :iban, :currency, :status, :limit, :openedAt)
            """)
        .param("id", a.id())
        .param("owner", a.ownerSubject())
        .param("customerId", a.customerId())
        .param("number", a.accountNumber())
        .param("iban", a.iban().value())
        .param("currency", a.currency().getCurrencyCode())
        .param("status", a.status().name())
        .param("limit", a.dailyTransferLimit().amount())
        .param("openedAt", Timestamp.from(a.openedAt()))
        .update();
  }

  @Override
  public List<Account> findByOwner(String ownerSubject) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE owner_subject = :owner ORDER BY opened_at")
        .param("owner", ownerSubject)
        .query(JdbcAccountRepository::map)
        .list();
  }

  @Override
  public Optional<Account> findByIdAndOwner(UUID id, String ownerSubject) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM accounts WHERE id = :id AND owner_subject = :owner")
        .param("id", id)
        .param("owner", ownerSubject)
        .query(JdbcAccountRepository::map)
        .optional();
  }

  @Override
  public Balances balances(UUID accountId) {
    String currency =
        jdbc.sql("SELECT currency FROM accounts WHERE id = :id")
            .param("id", accountId)
            .query(String.class)
            .single();
    var amounts =
        jdbc.sql(
                """
                SELECT
                  (SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END), 0)
                   FROM journal_postings WHERE account_id = :id) AS booked,
                  (SELECT COALESCE(SUM(amount), 0)
                   FROM reservations WHERE account_id = :id AND status = 'ACTIVE') AS held
                """)
            .param("id", accountId)
            .query((rs, row) -> new BigDecimal[] {rs.getBigDecimal("booked"), rs.getBigDecimal("held")})
            .single();
    Money booked = new Money(amounts[0], Currency.getInstance(currency));
    Money available = booked.minus(new Money(amounts[1], Currency.getInstance(currency)));
    return new Balances(available, booked);
  }

  @Override
  public int countOpenByOwner(String ownerSubject) {
    return jdbc.sql("SELECT count(*) FROM accounts WHERE owner_subject = :owner AND status <> 'CLOSED'")
        .param("owner", ownerSubject)
        .query(Integer.class)
        .single();
  }

  @Override
  public Optional<Account> lockByIdAndOwner(UUID id, String ownerSubject) {
    return jdbc.sql(
            "SELECT " + COLUMNS + " FROM accounts WHERE id = :id AND owner_subject = :owner FOR UPDATE")
        .param("id", id)
        .param("owner", ownerSubject)
        .query(JdbcAccountRepository::map)
        .optional();
  }

  @Override
  public List<Account> lockAll(UUID first, UUID second) {
    return jdbc.sql(
            "SELECT " + COLUMNS + " FROM accounts WHERE id IN (:first, :second) ORDER BY id FOR UPDATE")
        .param("first", first)
        .param("second", second)
        .query(JdbcAccountRepository::map)
        .list();
  }

  @Override
  public Optional<UUID> findIdByIban(Iban iban) {
    return jdbc.sql("SELECT id FROM accounts WHERE iban = :iban")
        .param("iban", iban.value())
        .query(UUID.class)
        .optional();
  }

  @Override
  public Money sentSince(UUID accountId, Currency currency, Instant since) {
    BigDecimal amount =
        jdbc.sql(
                """
                SELECT
                  (SELECT COALESCE(SUM(p.amount), 0)
                   FROM journal_postings p
                   JOIN journal_transactions j ON j.id = p.journal_id
                   WHERE p.account_id = :account AND p.direction = 'DEBIT'
                     AND j.kind = 'TRANSFER' AND j.created_at >= :since)
                  +
                  (SELECT COALESCE(SUM(amount), 0)
                   FROM reservations
                   WHERE account_id = :account AND status = 'ACTIVE' AND created_at >= :since)
                """)
            .param("account", accountId)
            .param("since", Timestamp.from(since))
            .query(BigDecimal.class)
            .single();
    return new Money(amount, currency);
  }

  private static Account map(ResultSet rs, int row) throws SQLException {
    String currency = rs.getString("currency");
    return new Account(
        rs.getObject("id", UUID.class),
        rs.getString("owner_subject"),
        rs.getObject("customer_id", UUID.class),
        rs.getLong("account_number"),
        new Iban(rs.getString("iban")),
        Currency.getInstance(currency),
        AccountStatus.valueOf(rs.getString("status")),
        new Money(rs.getBigDecimal("daily_transfer_limit"), Currency.getInstance(currency)),
        rs.getTimestamp("opened_at").toInstant());
  }
}
