package io.github.seadmustafa.polyglotbank.payment;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Payment service: accepts transfers and orchestrates the transfer saga.
 *
 * <p>Runs the transfer saga (fraud screening over gRPC, ledger holds, settlement, compensation),
 * writes its events to the outbox, resumes stalled transfers and serves analyst reviews.
 */
@SpringBootApplication
public class PaymentServiceApplication {

  public static void main(String[] args) {
    SpringApplication.run(PaymentServiceApplication.class, args);
  }
}
