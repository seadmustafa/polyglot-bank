package io.github.seadmustafa.polyglotbank.customer.adapter.web

import io.github.seadmustafa.polyglotbank.customer.application.CustomerService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Service-to-service: how to reach a customer. Requires the `customer-contact` role. */
@RestController
class ContactController(
    private val customers: CustomerService,
) {
    @GetMapping("/internal/v1/customers/{customerId}/contact")
    fun contact(
        @PathVariable customerId: UUID,
    ): ContactResponse {
        val customer = customers.contact(customerId)
        return ContactResponse(customer.id, customer.displayName, customer.email)
    }
}

data class ContactResponse(
    val customerId: UUID,
    val displayName: String,
    val email: String?,
)
