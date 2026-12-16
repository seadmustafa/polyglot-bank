package io.github.seadmustafa.polyglotbank.ledger.application;

import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.Balances;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import io.github.seadmustafa.polyglotbank.ledger.observability.TraceContextCarrier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/** Provides an authenticated, idempotent funding operation for local journeys and tests. */
@Service
public class FundingService {

  private final JdbcClient jdbc;
  private final AccountRepository accounts;
  private final TransactionOperations tx;
  private final Clock clock;
  private final TraceContextCarrier trace;

  public FundingService(
      JdbcClient jdbc,
      AccountRepository accounts,
      TransactionOperations tx,
      Clock clock,
      TraceContextCarrier trace) {
    this.jdbc = jdbc;
    this.accounts = accounts;
    this.tx = tx;
    this.clock = clock;
    this.trace = trace;
  }

  public record Fund(String ownerSubject, UUID accountId, String idempotencyKey, Money amount) {
    String requestHash() {
      return sha256(accountId + "|" + amount.amount().toPlainString() + "|" + amount.currency().getCurrencyCode());
    }
  }

  public record Funded(Account account, Balances balances, boolean replayed) {}

  public Funded fund(Fund command) {
    if (!command.amount().isPositive()) {
      throw new IllegalArgumentException("Deposit amount must be positive");
    }
    Optional<Funded> replay = replay(command);
    if (replay.isPresent()) {
      return replay.get();
    }

    try {
      return tx.execute(
          status -> {
            Account account =
                jdbc.sql(
                        """
                        SELECT id, owner_subject, customer_id, account_number, iban, currency, status,
                               daily_transfer_limit, opened_at
                        FROM accounts
                        WHERE id = :id AND owner_subject = :owner
                        FOR UPDATE
                        """)
                    .param("id", command.accountId())
                    .param("owner", command.ownerSubject())
                    .query(
                        (rs, row) ->
                            new Account(
                                rs.getObject("id", UUID.class),
                                rs.getString("owner_subject"),
                                rs.getObject("customer_id", UUID.class),
                                rs.getLong("account_number"),
                                new io.github.seadmustafa.polyglotbank.ledger.domain.Iban(rs.getString("iban")),
                                java.util.Currency.getInstance(rs.getString("currency")),
                                io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus.valueOf(
                                    rs.getString("status")),
                                new Money(
                                    rs.getBigDecimal("daily_transfer_limit"),
                                    java.util.Currency.getInstance(rs.getString("currency"))),
                                rs.getTimestamp("opened_at").toInstant()))
                    .optional()
                    .orElseThrow(AccountNotFoundException::new);

            if (account.status() != io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus.ACTIVE) {
              throw new AccountUnavailableException();
            }
            if (!account.currency().equals(command.amount().currency())) {
              throw new CurrencyMismatchException();
            }

            UUID journalId = UUID.randomUUID();
            Timestamp now = Timestamp.from(clock.instant());
            int inserted =
                jdbc.sql(
                        """
                        INSERT INTO funding_requests
                          (owner_subject, idem_key, request_hash, journal_id, booked_balance, available_balance, created_at)
                        VALUES (:owner, :key, :hash, :journal, 0, 0, :now)
                        ON CONFLICT (owner_subject, idem_key) DO NOTHING
                        """)
                    .param("owner", command.ownerSubject())
                    .param("key", command.idempotencyKey())
                    .param("hash", command.requestHash())
                    .param("journal", journalId)
                    .param("now", now)
                    .update();
            if (inserted == 0) {
              throw new DuplicateFundingException();
            }
            jdbc.sql(
                    """
                    INSERT INTO journal_transactions (id, kind, reference, created_at)
                    VALUES (:id, 'DEPOSIT', :reference, :now)
                    """)
                .param("id", journalId)
                .param("reference", "deposit:" + command.ownerSubject() + ":" + command.idempotencyKey())
                .param("now", now)
                .update();
            jdbc.sql(
                    """
                    INSERT INTO journal_postings
                      (journal_id, account_id, system_account, direction, amount, currency)
                    VALUES
                      (:journal, NULL, 'EXTERNAL_CASH', 'DEBIT', :amount, :currency),
                      (:journal, :account, NULL, 'CREDIT', :amount, :currency)
                    """)
                .param("journal", journalId)
                .param("account", account.id())
                .param("amount", command.amount().amount())
                .param("currency", command.amount().currency().getCurrencyCode())
                .update();

            jdbc.sql(
                    """
                    INSERT INTO outbox
                        (id, aggregatetype, aggregateid, type, payload, occurred_at, traceparent)
                    VALUES (:id, 'ledger', :account, 'FundsDeposited',
                            CAST(:payload AS JSONB), :occurredAt, :traceparent)
                    """)
                .param("id", UUID.randomUUID())
                .param("account", account.id().toString())
                .param(
                    "payload",
                    "{\"accountId\":\""
                        + account.id()
                        + "\",\"amount\":\""
                        + command.amount().amount().toPlainString()
                        + "\",\"currency\":\""
                        + command.amount().currency().getCurrencyCode()
                        + "\"}")
                .param("occurredAt", now)
                .param("traceparent", trace.traceparent())
                .update();
            Balances balances = accounts.balances(account.id());
            jdbc.sql(
                    """
                    UPDATE funding_requests
                    SET booked_balance = :booked, available_balance = :available
                    WHERE owner_subject = :owner AND idem_key = :key
                    """)
                .param("booked", balances.booked().amount())
                .param("available", balances.available().amount())
                .param("owner", command.ownerSubject())
                .param("key", command.idempotencyKey())
                .update();
            return new Funded(account, balances, false);
          });
    } catch (DuplicateFundingException e) {
      return replay(command).orElseThrow(() -> new IllegalStateException("funding idempotency key vanished", e));
    }
  }

  private Optional<Funded> replay(Fund command) {
    return jdbc.sql(
            """
            SELECT request_hash, booked_balance, available_balance FROM funding_requests
            WHERE owner_subject = :owner AND idem_key = :key
            """)
        .param("owner", command.ownerSubject())
        .param("key", command.idempotencyKey())
        .query(
            (rs, row) ->
                new Object[] {
                  rs.getString("request_hash"),
                  rs.getBigDecimal("booked_balance"),
                  rs.getBigDecimal("available_balance")
                })
        .optional()
        .map(
            existing -> {
              if (!existing[0].equals(command.requestHash())) {
                throw new AccountService.IdempotencyKeyReusedException();
              }
              Account account =
                  jdbc.sql(
                          """
                          SELECT id, owner_subject, customer_id, account_number, iban, currency, status,
                                 daily_transfer_limit, opened_at
                          FROM accounts WHERE id = :id AND owner_subject = :owner
                          """)
                      .param("id", command.accountId())
                      .param("owner", command.ownerSubject())
                      .query(
                          (rs, row) ->
                              new Account(
                                  rs.getObject("id", UUID.class),
                                  rs.getString("owner_subject"),
                                  rs.getObject("customer_id", UUID.class),
                                  rs.getLong("account_number"),
                                  new io.github.seadmustafa.polyglotbank.ledger.domain.Iban(rs.getString("iban")),
                                  java.util.Currency.getInstance(rs.getString("currency")),
                                  io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus.valueOf(
                                      rs.getString("status")),
                                  new Money(
                                      rs.getBigDecimal("daily_transfer_limit"),
                                      java.util.Currency.getInstance(rs.getString("currency"))),
                                  rs.getTimestamp("opened_at").toInstant()))
                      .optional()
                      .orElseThrow(AccountNotFoundException::new);
              Money booked = new Money((java.math.BigDecimal) existing[1], account.currency());
              Money available = new Money((java.math.BigDecimal) existing[2], account.currency());
              return new Funded(account, new Balances(available, booked), true);
            });
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  private static final class DuplicateFundingException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class AccountNotFoundException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class AccountUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  public static final class CurrencyMismatchException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}
