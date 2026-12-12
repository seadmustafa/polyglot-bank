package io.github.seadmustafa.polyglotbank.ledger.adapter.web;

import io.github.seadmustafa.polyglotbank.ledger.application.AccountService;
import io.github.seadmustafa.polyglotbank.ledger.domain.CustomerDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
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

  private static ProblemDetail problem(HttpStatus status, String title, String detail) {
    ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
    p.setTitle(title);
    return p;
  }
}
