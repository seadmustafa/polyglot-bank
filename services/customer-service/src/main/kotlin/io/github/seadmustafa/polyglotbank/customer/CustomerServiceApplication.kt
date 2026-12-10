package io.github.seadmustafa.polyglotbank.customer

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/**
 * Customer service: sign-up, KYC and customer profile.
 *
 * Phase 1 ships the runnable shell and the KYC state machine. Persistence, the outbox and the KYC
 * provider adapter arrive in Phase 2.
 */
@SpringBootApplication
class CustomerServiceApplication

fun main(args: Array<String>) {
    runApplication<CustomerServiceApplication>(*args)
}
