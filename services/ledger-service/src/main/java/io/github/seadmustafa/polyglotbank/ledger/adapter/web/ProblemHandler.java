package io.github.seadmustafa.polyglotbank.ledger.adapter.web;

import io.github.seadmustafa.polyglotbank.ledger.application.AccountService;
import io.github.seadmustafa.polyglotbank.ledger.application.FundingService;
import io.github.seadmustafa.polyglotbank.ledger.application.ReservationService;
import io.github.seadmustafa.polyglotbank.ledger.domain.CustomerDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Maps domain failures to RFC 9457 problems with fixed, non-leaking messages. */
@RestControllerAdvice
class ProblemHandler {

  private static final Logger log = LoggerFactory.getLogger(ProblemHandler.class);

  @ExceptionHandler(AccountService.KycNotApprovedException.class)
  ProblemDetail kycNotApproved() {
    return problem(HttpStatus.FORBIDDEN, "Forbidden", "Complete identity verification before opening an account.");
  }

  @ExceptionHandler(AccountService.AccountLimitReachedException.class)
  ProblemDetail accountLimit() {
    return problem(HttpStatus.CONFLICT, "Conflict", "You already hold the maximum number of open accounts.");
  }

  @ExceptionHandler(AccountService.IdempotencyKeyReusedException.class)
  ProblemDetail idempotencyConflict() {
    return problem(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "Unprocessable Content",
        "This Idempotency-Key was already used with a different request.");
  }

  @ExceptionHandler(CustomerDirectory.CustomerDirectoryUnavailableException.class)
  ProblemDetail customerServiceDown(CustomerDirectory.CustomerDirectoryUnavailableException e) {
    log.warn("customer service unavailable: {}", e.getMessage());
    return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "Try again shortly.");
  }

  @ExceptionHandler(FundingService.AccountNotFoundException.class)
  ProblemDetail fundingAccountNotFound() {
    return problem(HttpStatus.NOT_FOUND, "Not Found", "No such account.");
  }

  @ExceptionHandler(FundingService.AccountUnavailableException.class)
  ProblemDetail accountUnavailable() {
    return problem(HttpStatus.CONFLICT, "Conflict", "The account is not active.");
  }

  @ExceptionHandler(FundingService.CurrencyMismatchException.class)
  ProblemDetail depositCurrencyMismatch() {
    return problem(HttpStatus.UNPROCESSABLE_CONTENT, "Unprocessable Content", "Deposit currency must match the account.");
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ProblemDetail invalidAmount() {
    return problem(HttpStatus.BAD_REQUEST, "Bad Request", "The amount is invalid.");
  }

  @ExceptionHandler(ReservationService.AccountNotFoundException.class)
  ProblemDetail reservationAccountNotFound() {
    return problem(HttpStatus.NOT_FOUND, "Not Found", "No such account.");
  }

  @ExceptionHandler(ReservationService.DestinationNotFoundException.class)
  ProblemDetail destinationNotFound() {
    return codedProblem(
        HttpStatus.NOT_FOUND, "Not Found", "The destination account was not found.", "DESTINATION_UNAVAILABLE");
  }

  @ExceptionHandler(ReservationService.ReservationNotFoundException.class)
  ProblemDetail reservationNotFound() {
    return problem(HttpStatus.NOT_FOUND, "Not Found", "No such reservation.");
  }

  @ExceptionHandler(ReservationService.AccountUnavailableException.class)
  ProblemDetail reservationAccountUnavailable() {
    return codedProblem(HttpStatus.CONFLICT, "Conflict", "The account is not active.", "ACCOUNT_FROZEN");
  }

  @ExceptionHandler(ReservationService.CurrencyMismatchException.class)
  ProblemDetail reservationCurrencyMismatch() {
    return codedProblem(
        HttpStatus.CONFLICT, "Conflict", "The accounts do not use the same currency.", "DESTINATION_UNAVAILABLE");
  }

  @ExceptionHandler(ReservationService.InsufficientFundsException.class)
  ProblemDetail insufficientFunds() {
    return codedProblem(HttpStatus.CONFLICT, "Conflict", "Available funds are insufficient.", "INSUFFICIENT_FUNDS");
  }

  @ExceptionHandler(ReservationService.TransferLimitException.class)
  ProblemDetail transferLimit() {
    return codedProblem(HttpStatus.CONFLICT, "Conflict", "The daily transfer limit was exceeded.", "LIMIT_EXCEEDED");
  }

  @ExceptionHandler(ReservationService.TransferConflictException.class)
  ProblemDetail reservationConflict() {
    return codedProblem(HttpStatus.CONFLICT, "Conflict", "The transfer command conflicts with an earlier command.", "TRANSFER_CONFLICT");
  }

  /** No database connection came free in time: the service is overloaded or the database is down. */
  @ExceptionHandler({CannotCreateTransactionException.class, CannotGetJdbcConnectionException.class})
  ProblemDetail databaseBusy() {
    return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "Try again shortly.");
  }

  private static ProblemDetail problem(HttpStatus status, String title, String detail) {
    ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
    p.setTitle(title);
    return p;
  }

  private static ProblemDetail codedProblem(HttpStatus status, String title, String detail, String code) {
    ProblemDetail problem = problem(status, title, detail);
    problem.setProperty("code", code);
    return problem;
  }
}
