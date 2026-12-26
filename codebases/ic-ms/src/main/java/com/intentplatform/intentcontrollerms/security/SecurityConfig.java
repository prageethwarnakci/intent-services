package com.intentplatform.intentcontrollerms.security;

import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Resource-level and lifecycle-level authorization per ic-ms/ic_ms_specification.md section 26: IC
 * MS must not rely only on gateway authentication for these decisions. Mirrors id-ms's
 * BUSOPS/DEVOPS JWT resource-server pattern (see the sibling service's {@code SecurityConfig})
 * rather than inventing a separate model -- both services sit behind the same gateway/OEX identity
 * and role vocabulary.
 *
 * <p>Route rule shape: read and ordinary write operations (create, Draft update, report access)
 * require {@code BUSOPS} or {@code DEVOPS}; termination -- the one destructive, IC-MS owned
 * lifecycle operation -- requires {@code DEVOPS} specifically. Hub subscription routes require
 * {@code HUBOPS} or {@code DEVOPS}: subscription management is a platform-integration concern, not
 * a business-operations one.
 */
@Configuration
@EnableMethodSecurity
@EnableConfigurationProperties(IntentSecurityProperties.class)
public class SecurityConfig {

  private static final String INTENT_BASE = "/intentManagement/v5/intent";

  @Bean
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      JwtAuthenticationConverter jwtAuthenticationConverter,
      IcMsAuthenticationEntryPoint authenticationEntryPoint,
      IcMsAccessDeniedHandler accessDeniedHandler)
      throws Exception {
    http.csrf(csrf -> csrf.disable())
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            exceptions ->
                exceptions
                    .authenticationEntryPoint(authenticationEntryPoint)
                    .accessDeniedHandler(accessDeniedHandler))
        .authorizeHttpRequests(
            authorize ->
                authorize
                    .requestMatchers(HttpMethod.GET, "/health", "/ready")
                    .permitAll()
                    .requestMatchers("/error")
                    .permitAll()
                    // Hub subscription routes (both the strict TMF /hub and the domain-scoped
                    // /intent/hub route family) require HUBOPS or DEVOPS for every method and every
                    // path beneath them; any other authenticated caller is refused with 403
                    // INSUFFICIENT_ROLE. These rules precede the Intent-route rules, whose
                    // INTENT_BASE + "/*" patterns would otherwise capture /intent/hub.
                    .requestMatchers(
                        "/intentManagement/v5/hub",
                        "/intentManagement/v5/hub/**",
                        INTENT_BASE + "/hub",
                        INTENT_BASE + "/hub/**")
                    .hasAnyRole("HUBOPS", "DEVOPS")
                    // IntentReport is read-only reporting access; same role band as Intent reads.
                    .requestMatchers(HttpMethod.GET, INTENT_BASE + "/*/intentReport")
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    .requestMatchers(HttpMethod.GET, INTENT_BASE + "/*/intentReport/*")
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    // Termination is the one destructive Intent lifecycle operation IC MS itself
                    // performs; DEVOPS-only, matching id-ms's DELETE-is-DEVOPS-only precedent.
                    .requestMatchers(HttpMethod.DELETE, INTENT_BASE + "/*")
                    .hasRole("DEVOPS")
                    .requestMatchers(HttpMethod.GET, INTENT_BASE)
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    .requestMatchers(HttpMethod.GET, INTENT_BASE + "/*")
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    .requestMatchers(HttpMethod.POST, INTENT_BASE)
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    .requestMatchers(HttpMethod.PUT, INTENT_BASE + "/*")
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    .requestMatchers(HttpMethod.PATCH, INTENT_BASE + "/*")
                    .hasAnyRole("BUSOPS", "DEVOPS")
                    .anyRequest()
                    .authenticated())
        .oauth2ResourceServer(
            oauth2 ->
                oauth2
                    .authenticationEntryPoint(authenticationEntryPoint)
                    .accessDeniedHandler(accessDeniedHandler)
                    .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)));

    return http.build();
  }

  @Bean
  JwtDecoder jwtDecoder(IntentSecurityProperties properties) {
    SecretKey secretKey =
        new SecretKeySpec(properties.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withSecretKey(secretKey).macAlgorithm(MacAlgorithm.HS256).build();
    OAuth2TokenValidator<Jwt> issuerAndTimestamp =
        JwtValidators.createDefaultWithIssuer(properties.issuer());
    OAuth2TokenValidator<Jwt> audience =
        new JwtClaimValidator<List<String>>(
            "aud", audiences -> audiences != null && audiences.contains(properties.audience()));
    decoder.setJwtValidator(
        new DelegatingOAuth2TokenValidator<>(issuerAndTimestamp, audience, subject()));
    return decoder;
  }

  /** A token without a usable {@code sub} (see {@link UsableSubject}) is invalid. */
  private static OAuth2TokenValidator<Jwt> subject() {
    OAuth2Error error =
        new OAuth2Error("invalid_token", "The token does not carry a usable subject", null);
    return jwt ->
        UsableSubject.isUsable(rawSubject(jwt))
            ? OAuth2TokenValidatorResult.success()
            : OAuth2TokenValidatorResult.failure(error);
  }

  /**
   * Reads {@code sub} as received in the verified token, because the decoded claims convert a
   * numeric subject to text. Returns null when the token cannot be parsed or has no subject.
   */
  private static Object rawSubject(Jwt jwt) {
    try {
      return SignedJWT.parse(jwt.getTokenValue()).getPayload().toJSONObject().get("sub");
    } catch (ParseException | RuntimeException e) {
      return null;
    }
  }

  @Bean
  JwtAuthenticationConverter jwtAuthenticationConverter(IntentSecurityProperties properties) {
    JwtAuthenticationConverter authenticationConverter = new JwtAuthenticationConverter();
    authenticationConverter.setJwtGrantedAuthoritiesConverter(
        jwt -> authoritiesFromRoles(jwt, properties.rolesClaim()));
    return authenticationConverter;
  }

  private Collection<GrantedAuthority> authoritiesFromRoles(Jwt jwt, String rolesClaim) {
    Object rawRoles = jwt.getClaims().get(rolesClaim);
    if (rawRoles instanceof Collection<?> collection) {
      return collection.stream()
          .filter(String.class::isInstance)
          .map(String.class::cast)
          .flatMap(
              role ->
                  Stream.of(new SimpleGrantedAuthority("ROLE_" + role.toUpperCase(Locale.ROOT))))
          .map(GrantedAuthority.class::cast)
          .toList();
    }
    if (rawRoles instanceof String role) {
      return List.of(new SimpleGrantedAuthority("ROLE_" + role.toUpperCase(Locale.ROOT)));
    }
    return List.of();
  }
}
