package io.github.seadmustafa.polyglotbank.ledger.adapter.security;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Every /v1 call needs a valid Keycloak access token (signature, issuer, audience, expiry) and
 * the `customer` realm role. Stateless and token-authenticated, so cookie CSRF protection does
 * not apply; the gateway enforces CSRF for the browser.
 */
@Configuration
class SecurityConfig {

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
    http.authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                    .permitAll()
                    // Hold commands come from payment-service's own identity, never a customer.
                    .requestMatchers("/v1/ledger/**")
                    .hasRole("ledger-commands")
                    .requestMatchers("/v1/**")
                    .hasRole("customer")
                    .anyRequest()
                    .denyAll())
        .oauth2ResourceServer(rs -> rs.jwt(jwt -> jwt.jwtAuthenticationConverter(keycloakRoles())))
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(csrf -> csrf.disable())
        .httpBasic(basic -> basic.disable());
    return http.build();
  }

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  /** Maps Keycloak's `realm_access.roles` to ROLE_* authorities. */
  private static Converter<Jwt, AbstractAuthenticationToken> keycloakRoles() {
    return jwt -> {
      Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
      Object roles = realmAccess == null ? null : realmAccess.get("roles");
      List<GrantedAuthority> authorities =
          roles instanceof Collection<?> c
              ? c.stream()
                  .filter(String.class::isInstance)
                  .map(r -> (GrantedAuthority) new SimpleGrantedAuthority("ROLE_" + r))
                  .toList()
              : List.of();
      return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
    };
  }
}
