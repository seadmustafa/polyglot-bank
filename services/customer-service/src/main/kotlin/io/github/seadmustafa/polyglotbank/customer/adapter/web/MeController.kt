package io.github.seadmustafa.polyglotbank.customer.adapter.web

import io.github.seadmustafa.polyglotbank.customer.adapter.security.identity
import io.github.seadmustafa.polyglotbank.customer.application.CustomerService
import io.github.seadmustafa.polyglotbank.customer.domain.Customer
import io.github.seadmustafa.polyglotbank.customer.domain.DocumentType
import io.github.seadmustafa.polyglotbank.customer.domain.KycStatus
import io.github.seadmustafa.polyglotbank.customer.domain.KycSubmission
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import org.springframework.http.HttpStatus
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

/** `/v1/me`: the signed-in customer's own profile. Nobody can address another customer here. */
@RestController
@RequestMapping("/v1/me")
class MeController(
    private val customers: CustomerService,
) {
    @GetMapping
    fun me(auth: JwtAuthenticationToken): CustomerResponse = CustomerResponse.from(customers.getOrRegister(auth.identity()))

    @PostMapping("/kyc")
    @ResponseStatus(HttpStatus.ACCEPTED)
    fun submitKyc(
        auth: JwtAuthenticationToken,
        @Valid @RequestBody body: KycSubmissionRequest,
    ): CustomerResponse =
        CustomerResponse.from(
            customers.submitKyc(
                auth.identity(),
                KycSubmission(requireNotNull(body.documentType), requireNotNull(body.documentUploadId), requireNotNull(body.selfieUploadId)),
            ),
        )
}

/** Request body of POST /v1/me/kyc, as in the OpenAPI contract. */
data class KycSubmissionRequest(
    @field:NotNull val documentType: DocumentType?,
    @field:NotNull val documentUploadId: UUID?,
    @field:NotNull val selfieUploadId: UUID?,
)

/** The `Customer` schema of the OpenAPI contract. */
data class CustomerResponse(
    val customerId: UUID,
    val displayName: String,
    val email: String?,
    val kycStatus: String,
    val createdAt: Instant,
) {
    companion object {
        fun from(c: Customer) =
            CustomerResponse(
                customerId = c.id,
                displayName = c.displayName,
                email = c.email,
                kycStatus =
                    when (c.kycStatus) {
                        KycStatus.AwaitingDocuments -> "AWAITING_DOCUMENTS"
                        is KycStatus.InReview -> "IN_REVIEW"
                        KycStatus.Approved -> "APPROVED"
                        is KycStatus.Rejected -> "REJECTED"
                    },
                createdAt = c.createdAt,
            )
    }
}
