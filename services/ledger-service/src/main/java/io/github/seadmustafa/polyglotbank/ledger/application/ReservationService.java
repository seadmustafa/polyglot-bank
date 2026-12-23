package io.github.seadmustafa.polyglotbank.ledger.application;

import io.github.seadmustafa.polyglotbank.ledger.domain.Account;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountEvent;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountOutbox;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.AccountStatus;
import io.github.seadmustafa.polyglotbank.ledger.domain.Iban;
import io.github.seadmustafa.polyglotbank.ledger.domain.Journal;
import io.github.seadmustafa.polyglotbank.ledger.domain.Money;
import io.github.seadmustafa.polyglotbank.ledger.domain.Reservation;
import io.github.seadmustafa.polyglotbank.ledger.domain.ReservationRepository;
import io.github.seadmustafa.polyglotbank.ledger.domain.ReservationStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

/** Places, settles and releases transfer holds using balanced journal postings. */
@Service
public class ReservationService {

  private static final Duration LIMIT_WINDOW = Duration.ofDays(1);

  private final AccountRepository accounts;
  private final ReservationRepository reservations;
  private final Journal journal;
  private final AccountOutbox outbox;
  private final TransactionOperations tx;
  private final Clock clock;

  public ReservationService(
      AccountRepository accounts,
      ReservationRepository reservations,
      Journal journal,
      AccountOutbox outbox,
      TransactionOperations tx,
      Clock clock) {
    this.accounts = accounts;
    this.reservations = reservations;
    this.journal = journal;
    this.outbox = outbox;
    this.tx = tx;
    this.clock = clock;
  }

  /** Holds the amount on the source account; repeating the same request returns the same hold. */
  public Reservation reserve(String owner, UUID transferId, UUID sourceAccountId, Money amount) {
    if (!amount.isPositive()) {
      throw new IllegalArgumentException("Transfer amount must be positive");
    }
    return tx.execute(
        status -> {
          Account source = lockOwned(sourceAccountId, owner);
          if (source.status() != AccountStatus.ACTIVE) {
            throw new AccountUnavailableException();
          }
          if (!source.currency().equals(amount.currency())) {
            throw new CurrencyMismatchException();
          }
          Optional<Reservation> existing = reservations.lockByTransferId(transferId);
          if (existing.isPresent()) {
            Reservation reservation = existing.get();
            if (!reservation.sourceAccountId().equals(sourceAccountId)
                || !reservation.amount().equals(amount)) {
              throw new TransferConflictException();
            }
            return reservation;
          }
          if (accounts.balances(source.id()).available().compareTo(amount) < 0) {
            throw new InsufficientFundsException();
          }
          Instant now = clock.instant();
          Money sentToday = accounts.sentSince(source.id(), source.currency(), now.minus(LIMIT_WINDOW));
          if (sentToday.plus(amount).compareTo(source.dailyTransferLimit()) > 0) {
            throw new TransferLimitException();
          }
          Reservation reservation =
              new Reservation(transferId, source.id(), amount, ReservationStatus.ACTIVE);
          reservations.insert(reservation, now);
          outbox.append(new AccountEvent.FundsReserved(transferId, source.id(), amount, now));
          return reservation;
        });
  }

  /** Books the held amount from the source to the destination; a settled hold is returned as is. */
  public Reservation commit(
      String owner, UUID transferId, UUID sourceAccountId, String destinationIban) {
    return tx.execute(
        status -> {
          Reservation reservation = lockReservation(transferId, sourceAccountId);
          if (!reservation.isActive()) {
            return reservation;
          }
          UUID destinationId =
              accounts
                  .findIdByIban(new Iban(destinationIban))
                  .orElseThrow(DestinationNotFoundException::new);
          if (sourceAccountId.equals(destinationId)) {
            throw new DestinationNotFoundException();
          }
          List<Account> locked = accounts.lockAll(sourceAccountId, destinationId);
          Account source = find(locked, sourceAccountId).orElseThrow(AccountNotFoundException::new);
          Account destination =
              find(locked, destinationId).orElseThrow(DestinationNotFoundException::new);
          if (!source.ownerSubject().equals(owner)) {
            throw new AccountNotFoundException();
          }
          if (source.status() != AccountStatus.ACTIVE
              || destination.status() != AccountStatus.ACTIVE) {
            throw new AccountUnavailableException();
          }
          Money amount = reservation.amount();
          if (!source.currency().equals(destination.currency())
              || !amount.currency().equals(destination.currency())) {
            throw new CurrencyMismatchException();
          }
          UUID journalId = UUID.randomUUID();
          Instant now = clock.instant();
          journal.recordTransfer(
              journalId, sourceAccountId, destinationId, amount, "transfer:" + transferId, now);
          reservations.updateStatus(transferId, ReservationStatus.COMMITTED, now);
          outbox.append(
              new AccountEvent.ReservationCommitted(
                  transferId, source.id(), destinationId, journalId, amount, now));
          return reservation.withStatus(ReservationStatus.COMMITTED);
        });
  }

  /** Lets the hold go without moving money; a settled hold is returned as is. */
  public Reservation release(String owner, UUID transferId, UUID sourceAccountId) {
    return tx.execute(
        status -> {
          Account source = lockOwned(sourceAccountId, owner);
          Reservation reservation = lockReservation(transferId, sourceAccountId);
          if (!reservation.isActive()) {
            return reservation;
          }
          Instant now = clock.instant();
          reservations.updateStatus(transferId, ReservationStatus.RELEASED, now);
          outbox.append(new AccountEvent.ReservationReleased(transferId, source.id(), now));
          return reservation.withStatus(ReservationStatus.RELEASED);
        });
  }

  private Account lockOwned(UUID accountId, String owner) {
    return accounts.lockByIdAndOwner(accountId, owner).orElseThrow(AccountNotFoundException::new);
  }

  private Reservation lockReservation(UUID transferId, UUID sourceAccountId) {
    Reservation reservation =
        reservations.lockByTransferId(transferId).orElseThrow(ReservationNotFoundException::new);
    if (!reservation.sourceAccountId().equals(sourceAccountId)) {
      throw new AccountNotFoundException();
    }
    return reservation;
  }

  private static Optional<Account> find(List<Account> accounts, UUID id) {
    return accounts.stream().filter(a -> a.id().equals(id)).findFirst();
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
