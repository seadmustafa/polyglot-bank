package io.github.seadmustafa.polyglotbank.payment.adapter.security;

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

@Configuration
class SecurityConfig {

  @Bean
  SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
    http.authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                    .permitAll()
                    .requestMatchers("/v1/transfers/**")
                    .hasRole("customer")
                    .requestMatchers("/v1/fraud/reviews/**")
                    .hasRole("analyst")
                    .anyRequest()
                    .denyAll())
        .oauth2ResourceServer(rs -> rs.jwt(jwt -> jwt.jwtAuthenticationConverter(keycloakRoles())))
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        // Bearer-token API: browsers never send credentials here (no cookies, no sessions); the
        // gateway enforces CSRF for the browser. The API paths are exempt, everything else keeps
        // Spring's default protection.
        .csrf(csrf -> csrf.ignoringRequestMatchers("/v1/**"))
        .httpBasic(basic -> basic.disable());
    return http.build();
  }

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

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
