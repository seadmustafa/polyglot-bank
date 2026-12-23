package io.github.seadmustafa.polyglotbank.ledger.adapter.persistence;

import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import io.github.seadmustafa.polyglotbank.ledger.domain.Reservation;
import io.github.seadmustafa.polyglotbank.ledger.domain.ReservationRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.ReservationStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Currency;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Holds in the {@code reservations} table. */
@Repository
class JdbcReservationRepository implements ReservationRepository {

  private final JdbcClient jdbc;

  JdbcReservationRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public Optional<Reservation> lockByTransferId(UUID transferId) {
    return jdbc.sql(
            """
            SELECT transfer_id, account_id, amount, currency, status
            FROM reservations WHERE transfer_id = :transfer FOR UPDATE
            """)
        .param("transfer", transferId)
        .query(JdbcReservationRepository::map)
        .optional();
  }

  @Override
  public void insert(Reservation reservation, Instant at) {
    jdbc.sql(
            """
            INSERT INTO reservations
              (transfer_id, account_id, amount, currency, status, created_at, updated_at)
            VALUES (:transfer, :account, :amount, :currency, :status, :now, :now)
            """)
        .param("transfer", reservation.transferId())
        .param("account", reservation.sourceAccountId())
        .param("amount", reservation.amount().amount())
        .param("currency", reservation.amount().currency().getCurrencyCode())
        .param("status", reservation.status().name())
        .param("now", Timestamp.from(at))
        .update();
  }

  @Override
  public void updateStatus(UUID transferId, ReservationStatus status, Instant at) {
    jdbc.sql(
            "UPDATE reservations SET status = :status, updated_at = :now WHERE transfer_id = :transfer")
        .param("status", status.name())
        .param("now", Timestamp.from(at))
        .param("transfer", transferId)
        .update();
  }

  private static Reservation map(ResultSet rs, int row) throws SQLException {
    return new Reservation(
        rs.getObject("transfer_id", UUID.class),
        rs.getObject("account_id", UUID.class),
        new Money(rs.getBigDecimal("amount"), Currency.getInstance(rs.getString("currency"))),
        ReservationStatus.valueOf(rs.getString("status")));
  }
}
