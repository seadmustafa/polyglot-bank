package io.github.seadmustafa.polyglotbank.payment.adapter.web;

import io.github.seadmustafa.polyglotbank.payment.application.TransferOrchestrator;
import io.github.seadmustafa.polyglotbank.payment.application.TransferService;
import io.github.seadmustafa.polyglotbank.payment.domain.CustomerUnavailableException;
import io.github.seadmustafa.polyglotbank.payment.domain.LedgerRejectedException;
import io.github.seadmustafa.polyglotbank.payment.domain.LedgerUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ProblemHandler {

  @ExceptionHandler(TransferService.IdempotencyKeyReusedException.class)
  ProblemDetail idempotencyConflict() {
    return problem(
        HttpStatus.UNPROCESSABLE_CONTENT,
        "Unprocessable Content",
        "This Idempotency-Key was already used with a different request.");
  }

  @ExceptionHandler(TransferService.TransferNotFoundException.class)
  ProblemDetail transferNotFound() {
    return problem(HttpStatus.NOT_FOUND, "Not Found", "No such transfer.");
  }

  @ExceptionHandler(TransferService.InvalidTransferTransitionException.class)
  ProblemDetail invalidTransition() {
    return problem(HttpStatus.CONFLICT, "Conflict", "The transfer is not in a state that allows this action.");
  }

  @ExceptionHandler(TransferOrchestrator.KycNotApprovedException.class)
  ProblemDetail kycNotApproved() {
    return problem(HttpStatus.FORBIDDEN, "Forbidden", "Complete identity verification before sending a transfer.");
  }

  @ExceptionHandler(LedgerUnavailableException.class)
  ProblemDetail ledgerUnavailable() {
    return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "Try again shortly.");
  }

  @ExceptionHandler(CustomerUnavailableException.class)
  ProblemDetail customerUnavailable() {
    return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "Try again shortly.");
  }

  @ExceptionHandler(LedgerRejectedException.class)
  ProblemDetail ledgerRejected() {
    return problem(HttpStatus.CONFLICT, "Conflict", "The transfer could not be completed.");
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ProblemDetail invalidRequest() {
    return problem(HttpStatus.BAD_REQUEST, "Bad Request", "The transfer request is invalid.");
  }

  /** No database connection came free in time: the service is overloaded or the database is down. */
  @ExceptionHandler({CannotCreateTransactionException.class, CannotGetJdbcConnectionException.class})
  ProblemDetail databaseBusy() {
    return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "Try again shortly.");
  }

  private static ProblemDetail problem(HttpStatus status, String title, String detail) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
    problem.setTitle(title);
    return problem;
  }
}
