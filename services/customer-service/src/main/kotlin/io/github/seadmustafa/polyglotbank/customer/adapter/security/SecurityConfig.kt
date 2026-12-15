package io.github.seadmustafa.polyglotbank.customer.adapter.security

import io.github.seadmustafa.polyglotbank.customer.domain.Identity
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.convert.converter.Converter
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain
import java.time.Clock

/**
 * Every /v1 call needs a valid access token from Keycloak (signature, issuer, audience and
 * expiry are checked by Spring Security) and the `customer` realm role. `/internal` lookups are
 * for other services' own identities with the `customer-contact` role; the gateway never routes
 * them. The service is
 * stateless and token-authenticated, so cookie-based CSRF protection does not apply here; the
 * gateway enforces CSRF for the browser.
 */
@Configuration
class SecurityConfig {
    @Bean
    fun securityFilterChain(http: HttpSecurity): SecurityFilterChain {
        http
            .authorizeHttpRequests {
                it
                    .requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                    .permitAll()
                    .requestMatchers("/internal/**")
                    .hasRole("customer-contact")
                    .requestMatchers("/v1/**")
                    .hasRole("customer")
                    .anyRequest()
                    .denyAll()
            }.oauth2ResourceServer { rs -> rs.jwt { it.jwtAuthenticationConverter(keycloakRoles()) } }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .csrf { it.disable() }
        return http.build()
    }

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    /** Maps Keycloak's `realm_access.roles` to ROLE_* authorities. */
    private fun keycloakRoles(): Converter<Jwt, AbstractAuthenticationToken> =
        Converter { jwt ->
            val realmAccess = jwt.getClaimAsMap("realm_access") ?: emptyMap<String, Any>()
            val roles = (realmAccess["roles"] as? Collection<*>).orEmpty().filterIsInstance<String>()
            JwtAuthenticationToken(jwt, roles.map { SimpleGrantedAuthority("ROLE_$it") }, requireNotNull(jwt.subject) { "token has no subject" })
        }
}

/** Reads the caller's identity from a verified token. */
fun JwtAuthenticationToken.identity(): Identity =
    Identity(
        subject = requireNotNull(token.subject) { "token has no subject" },
        email = token.getClaimAsString("email"),
        name = token.getClaimAsString("name") ?: token.getClaimAsString("preferred_username"),
    )
