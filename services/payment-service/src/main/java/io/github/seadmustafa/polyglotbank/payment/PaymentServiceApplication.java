package io.github.seadmustafa.polyglotbank.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Payment service: accepts transfers and orchestrates the transfer saga.
 *
 * <p>Phase 1 ships the runnable shell and the {@code IdempotencyKey} value object. The saga, its
 * outbox and the fraud client arrive in Phase 3.
 */
@SpringBootApplication
public class PaymentServiceApplication {

  public static void main(String[] args) {
    SpringApplication.run(PaymentServiceApplication.class, args);
  }
}
