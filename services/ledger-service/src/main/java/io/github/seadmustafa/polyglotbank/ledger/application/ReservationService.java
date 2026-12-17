package io.github.seadmustafa.polyglotbank.ledger.application;

import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus;
import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.Iban;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import io.github.seadmustafa.polyglotbank.ledger.observability.TraceContextCarrier;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/** Places, settles and releases transfer holds using balanced journal postings. */
@Service
public class ReservationService {

  private final JdbcClient jdbc;
  private final TransactionOperations tx;
  private final Clock clock;
  private final TraceContextCarrier trace;

  public ReservationService(
      JdbcClient jdbc, TransactionOperations tx, Clock clock, TraceContextCarrier trace) {
    this.jdbc = jdbc;
    this.tx = tx;
    this.clock = clock;
    this.trace = trace;
  }

  public record Reservation(UUID transferId, UUID sourceAccountId, Money amount, String status) {}

  public Reservation reserve(String owner, UUID transferId, UUID sourceAccountId, Money amount) {
    if (!amount.isPositive()) {
      throw new IllegalArgumentException("Transfer amount must be positive");
    }
    return tx.execute(
        status -> {
          Account source = lockAccount(sourceAccountId, owner);
          if (source.status() != AccountStatus.ACTIVE) {
            throw new AccountUnavailableException();
          }
          if (!source.currency().equals(amount.currency())) {
            throw new CurrencyMismatchException();
          }
          var existing =
              jdbc.sql("SELECT account_id, amount, currency, status FROM reservations WHERE transfer_id = :id FOR UPDATE")
                  .param("id", transferId)
                  .query(
                      (rs, row) ->
                          new Reservation(
                              transferId,
                              rs.getObject("account_id", UUID.class),
                              new Money(rs.getBigDecimal("amount"), Currency.getInstance(rs.getString("currency"))),
                              rs.getString("status")))
                  .optional();
          if (existing.isPresent()) {
            Reservation reservation = existing.get();
            if (!reservation.sourceAccountId().equals(sourceAccountId)
                || !reservation.amount().equals(amount)) {
              throw new TransferConflictException();
            }
            return reservation;
          }

          Balances balances = balance(source.id(), amount.currency());
          if (balances.available().compareTo(amount) < 0) {
            throw new InsufficientFundsException();
          }
          Money sentToday =
              sentSince(
                  source.id(),
                  source.currency(),
                  clock.instant().minus(java.time.Duration.ofDays(1)));
          if (sentToday.plus(amount).compareTo(source.dailyTransferLimit()) > 0) {
            throw new TransferLimitException();
          }
          Timestamp now = Timestamp.from(clock.instant());
          jdbc.sql(
                  """
                  INSERT INTO reservations (transfer_id, account_id, amount, currency, status, created_at, updated_at)
                  VALUES (:transfer, :account, :amount, :currency, 'ACTIVE', :now, :now)
                  """)
              .param("transfer", transferId)
              .param("account", source.id())
              .param("amount", amount.amount())
              .param("currency", amount.currency().getCurrencyCode())
              .param("now", now)
              .update();
          appendEvent(
              "FundsReserved",
              source.id(),
              transferId,
              "{\"transferId\":\""
                  + transferId
                  + "\",\"sourceAccountId\":\""
                  + source.id()
                  + "\","
                  + moneyFields(amount)
                  + "}",
              now);
          return new Reservation(transferId, source.id(), amount, "ACTIVE");
        });
  }

  public Reservation commit(String owner, UUID transferId, UUID sourceAccountId, String destinationIban) {
    return tx.execute(
        status -> {
          Reservation reservation =
              jdbc.sql(
                      """
                      SELECT transfer_id, account_id, amount, currency, status
                      FROM reservations WHERE transfer_id = :transfer FOR UPDATE
                      """)
                  .param("transfer", transferId)
                  .query(
                      (rs, row) ->
                          new Reservation(
                              rs.getObject("transfer_id", UUID.class),
                              rs.getObject("account_id", UUID.class),
                              new Money(rs.getBigDecimal("amount"), Currency.getInstance(rs.getString("currency"))),
                              rs.getString("status")))
                  .optional()
                  .orElseThrow(ReservationNotFoundException::new);
          if (!reservation.sourceAccountId().equals(sourceAccountId)) {
            throw new AccountNotFoundException();
          }
          if (!reservation.status().equals("ACTIVE")) {
            return reservation;
          }

          UUID destinationId =
              jdbc.sql("SELECT id FROM accounts WHERE iban = :iban")
                  .param("iban", new Iban(destinationIban).value())
                  .query(UUID.class)
                  .optional()
                  .orElseThrow(DestinationNotFoundException::new);
          if (sourceAccountId.equals(destinationId)) {
            throw new DestinationNotFoundException();
          }
          List<Account> locked =
              jdbc.sql("SELECT * FROM accounts WHERE id IN (:source, :destination) ORDER BY id FOR UPDATE")
                  .param("source", sourceAccountId)
                  .param("destination", destinationId)
                  .query(ReservationService::mapAccount)
                  .list();
          Account source = locked.stream().filter(a -> a.id().equals(sourceAccountId)).findFirst().orElseThrow(AccountNotFoundException::new);
          Account destination = locked.stream().filter(a -> a.id().equals(destinationId)).findFirst().orElseThrow(DestinationNotFoundException::new);
          if (!source.ownerSubject().equals(owner)) {
            throw new AccountNotFoundException();
          }
          if (source.status() != AccountStatus.ACTIVE || destination.status() != AccountStatus.ACTIVE) {
            throw new AccountUnavailableException();
          }
          if (!source.currency().equals(destination.currency())
              || !reservation.amount().currency().equals(destination.currency())) {
            throw new CurrencyMismatchException();
          }

          UUID journalId = UUID.randomUUID();
          Timestamp now = Timestamp.from(clock.instant());
          jdbc.sql(
                  """
                  INSERT INTO journal_transactions (id, kind, reference, created_at)
                  VALUES (:id, 'TRANSFER', :reference, :now)
                  """)
              .param("id", journalId)
              .param("reference", "transfer:" + transferId)
              .param("now", now)
              .update();
          jdbc.sql(
                  """
                  INSERT INTO journal_postings
                    (journal_id, account_id, system_account, direction, amount, currency)
                  VALUES
                    (:journal, :source, NULL, 'DEBIT', :amount, :currency),
                    (:journal, :destination, NULL, 'CREDIT', :amount, :currency)
                  """)
              .param("journal", journalId)
              .param("source", sourceAccountId)
              .param("destination", destinationId)
              .param("amount", reservation.amount().amount())
              .param("currency", reservation.amount().currency().getCurrencyCode())
              .update();
          jdbc.sql("UPDATE reservations SET status = 'COMMITTED', updated_at = :now WHERE transfer_id = :transfer")
              .param("now", now)
              .param("transfer", transferId)
              .update();
          appendEvent(
              "ReservationCommitted",
              source.id(),
              transferId,
              "{\"transferId\":\""
                  + transferId
                  + "\",\"sourceAccountId\":\""
                  + sourceAccountId
                  + "\",\"destinationAccountId\":\""
                  + destinationId
                  + "\",\"journalEntryId\":\""
                  + journalId
                  + "\","
                  + moneyFields(reservation.amount())
                  + "}",
              now);
          return new Reservation(transferId, source.id(), reservation.amount(), "COMMITTED");
        });
  }

  public Reservation release(String owner, UUID transferId, UUID sourceAccountId) {
    return tx.execute(
        status -> {
          Account source = lockAccount(sourceAccountId, owner);
          Reservation reservation =
              jdbc.sql(
                      """
                      SELECT transfer_id, account_id, amount, currency, status
                      FROM reservations WHERE transfer_id = :transfer FOR UPDATE
                      """)
                  .param("transfer", transferId)
                  .query(
                      (rs, row) ->
                          new Reservation(
                              rs.getObject("transfer_id", UUID.class),
                              rs.getObject("account_id", UUID.class),
                              new Money(rs.getBigDecimal("amount"), Currency.getInstance(rs.getString("currency"))),
                              rs.getString("status")))
                  .optional()
                  .orElseThrow(ReservationNotFoundException::new);
          if (!reservation.sourceAccountId().equals(sourceAccountId)) {
            throw new AccountNotFoundException();
          }
          if (!reservation.status().equals("ACTIVE")) {
            return reservation;
          }
          Timestamp now = Timestamp.from(clock.instant());
          jdbc.sql("UPDATE reservations SET status = 'RELEASED', updated_at = :now WHERE transfer_id = :transfer")
              .param("now", now)
              .param("transfer", transferId)
              .update();
          appendEvent(
              "ReservationReleased",
              source.id(),
              transferId,
              "{\"transferId\":\"" + transferId + "\",\"sourceAccountId\":\"" + source.id() + "\"}",
              now);
          return new Reservation(transferId, source.id(), reservation.amount(), "RELEASED");
        });
  }

  private Account lockAccount(UUID id, String owner) {
    return jdbc.sql("SELECT * FROM accounts WHERE id = :id AND owner_subject = :owner FOR UPDATE")
        .param("id", id)
        .param("owner", owner)
        .query(ReservationService::mapAccount)
        .optional()
        .orElseThrow(AccountNotFoundException::new);
  }

  private Balances balance(UUID accountId, Currency currency) {
    var values =
        jdbc.sql(
                """
                SELECT
                  (SELECT COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END), 0)
                   FROM journal_postings WHERE account_id = :id) AS booked,
                  (SELECT COALESCE(SUM(amount), 0)
                   FROM reservations WHERE account_id = :id AND status = 'ACTIVE') AS held
                """)
            .param("id", accountId)
            .query((rs, row) -> new java.math.BigDecimal[] {rs.getBigDecimal("booked"), rs.getBigDecimal("held")})
            .single();
    Money booked = new Money(values[0], currency);
    return new Balances(booked.minus(new Money(values[1], currency)), booked);
  }

  private Money sentSince(UUID accountId, Currency currency, java.time.Instant since) {
    var amount =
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
            .query(java.math.BigDecimal.class)
            .single();
    return new Money(amount, currency);
  }

  /**
   * The amount as the flat {@code "amount"} and {@code "currency"} fields that FundsDeposited also
   * uses. Money always has four decimal places, so the value is a plain decimal string such as
   * "30.0000", and the currency is an ISO code: neither needs escaping.
   */
  static String moneyFields(Money money) {
    return "\"amount\":\""
        + money.amount().toPlainString()
        + "\",\"currency\":\""
        + money.currency().getCurrencyCode()
        + "\"";
  }

  private void appendEvent(String type, UUID accountId, UUID transferId, String payload, Timestamp now) {
    jdbc.sql(
            """
            INSERT INTO outbox
                (id, aggregatetype, aggregateid, type, payload, occurred_at, traceparent)
            VALUES (:id, 'ledger', :account, :type, CAST(:payload AS JSONB), :now, :traceparent)
            """)
        .param("id", UUID.randomUUID())
        .param("account", accountId.toString())
        .param("type", type)
        .param("payload", payload)
        .param("now", now)
        .param("traceparent", trace.traceparent())
        .update();
  }

  private static Account mapAccount(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
    Currency currency = Currency.getInstance(rs.getString("currency"));
    return new Account(
        rs.getObject("id", UUID.class),
        rs.getString("owner_subject"),
        rs.getObject("customer_id", UUID.class),
        rs.getLong("account_number"),
        new Iban(rs.getString("iban")),
        currency,
        AccountStatus.valueOf(rs.getString("status")),
        new Money(rs.getBigDecimal("daily_transfer_limit"), currency),
        rs.getTimestamp("opened_at").toInstant());
  }

  public static class AccountNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class AccountUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class CurrencyMismatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class InsufficientFundsException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class TransferLimitException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class TransferConflictException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class ReservationNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static class DestinationNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
