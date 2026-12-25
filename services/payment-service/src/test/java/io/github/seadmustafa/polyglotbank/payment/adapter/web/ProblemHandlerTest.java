package io.github.seadmustafa.polyglotbank.payment.adapter.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

class ProblemHandlerTest {

  @Test
  void anExhaustedConnectionPoolIsServiceUnavailable() {
    ProblemDetail problem = new ProblemHandler().databaseBusy();

    assertThat(problem.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value());
    assertThat(problem.getDetail()).isEqualTo("Try again shortly.");
  }

  @Test
  void bothWaysOfMissingAConnectionAreHandled() {
    var handlers = new ExceptionHandlerMethodResolver(ProblemHandler.class);

    assertThat(handlers.resolveMethod(new CannotCreateTransactionException("busy")))
        .isNotNull()
        .isEqualTo(handlers.resolveMethod(new CannotGetJdbcConnectionException("busy")));
  }
}
