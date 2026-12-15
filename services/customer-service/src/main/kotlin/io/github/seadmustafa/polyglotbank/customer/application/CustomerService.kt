package io.github.seadmustafa.polyglotbank.customer.application

import io.github.seadmustafa.polyglotbank.customer.domain.Customer
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerEventOutbox
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerRepository
import io.github.seadmustafa.polyglotbank.customer.domain.Identity
import io.github.seadmustafa.polyglotbank.customer.domain.KycSubmission
import io.github.seadmustafa.polyglotbank.customer.domain.KycVerifier
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Use cases of the customer service. Transaction boundaries live here, never in adapters. */
@Service
class CustomerService(
    private val customers: CustomerRepository,
    private val outbox: CustomerEventOutbox,
    private val kycVerifier: KycVerifier,
    private val clock: Clock,
) {
    /**
     * Returns the caller's customer record, signing them up on first sight. Safe under concurrent
     * first requests: the insert is conditional on the subject, so only one wins and only the
     * winner emits CustomerRegistered.
     */
    @Transactional
    fun getOrRegister(identity: Identity): Customer {
        customers.findBySubject(identity.subject)?.let { return it }
        val (customer, registered) = Customer.register(identity, UUID.randomUUID(), clock.instant().truncatedTo(ChronoUnit.MICROS))
        if (customers.insertIfAbsent(customer)) {
            outbox.append(listOf(registered))
            return customer
        }
        return customers.findBySubject(identity.subject)
            ?: error("customer ${identity.subject} vanished after a conflicting insert")
    }

    /**
     * Submits documents for verification. The stub provider answers synchronously; a real
     * provider would answer through a callback, handled in a later phase.
     */
    /**
     * Contact details for another service acting under its own identity (the notification
     * service). Events never carry personal data, so it asks here when it needs to reach someone.
     */
    @Transactional(readOnly = true)
    fun contact(customerId: UUID): Customer = customers.findById(customerId) ?: throw CustomerNotFoundException()

    @Transactional
    fun submitKyc(
        identity: Identity,
        submission: KycSubmission,
    ): Customer {
        val customer = getOrRegister(identity)
        val decision = kycVerifier.verify(submission)
        val (updated, events) = customer.submitKyc(decision, clock.instant())
        if (!customers.update(updated)) throw ConcurrentUpdateException()
        outbox.append(events)
        return updated.copy(version = customer.version + 1)
    }
}

/** No customer has this id. */
class CustomerNotFoundException : RuntimeException("No such customer")

/** Another request changed the customer first; the client may retry. */
class ConcurrentUpdateException : RuntimeException("The customer was changed by another request")
