package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerAuthenticationManagerResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.ExceptionTranslationFilter;

@Configuration
@EnableMethodSecurity
@EnableConfigurationProperties(IntentSecurityProperties.class)
public class SecurityConfig {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  @Bean
  SecurityFilterChain securityFilterChain(
      HttpSecurity http,
      JwtIssuerAuthenticationManagerResolver authenticationManagerResolver,
      IdMsAuthenticationEntryPoint authenticationEntryPoint,
      IdMsAccessDeniedHandler accessDeniedHandler,
      GroupContextFilter groupContextFilter,
      GroupAuthorizationStatus groupAuthorizationStatus,
      GatewayIdentity gatewayIdentity)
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
            authorize -> {
              authorize
                  .requestMatchers(PermittedRoutes.MATCHER)
                  .permitAll()
                  .requestMatchers(HttpMethod.POST, SPEC_BASE + "/hub")
                  .hasAnyRole("HUBOPS", "DEVOPS");
              authorizeReads(authorize, SPEC_BASE + "/hub/*", "HUBOPS", "DEVOPS");
              authorize
                  .requestMatchers(HttpMethod.DELETE, SPEC_BASE + "/hub/*")
                  .hasAnyRole("HUBOPS", "DEVOPS");
              authorizeReads(authorize, SPEC_BASE, "BUSOPS", "DEVOPS");
              authorizeReads(authorize, SPEC_BASE + "/draft/*", "BUSOPS", "DEVOPS");
              authorizeReads(authorize, SPEC_BASE + "/*", "BUSOPS", "DEVOPS");
              authorize
                  .requestMatchers(HttpMethod.POST, SPEC_BASE)
                  .hasAnyRole("BUSOPS", "DEVOPS")
                  .requestMatchers(HttpMethod.PUT, SPEC_BASE + "/draft/*")
                  .hasAnyRole("BUSOPS", "DEVOPS")
                  .requestMatchers(HttpMethod.PATCH, SPEC_BASE + "/draft/*")
                  .hasAnyRole("BUSOPS", "DEVOPS")
                  .requestMatchers(HttpMethod.DELETE, SPEC_BASE + "/draft/*")
                  .hasRole("DEVOPS")
                  .requestMatchers(HttpMethod.DELETE, SPEC_BASE + "/*")
                  .hasRole("DEVOPS")
                  .anyRequest()
                  .authenticated();
            })
        .oauth2ResourceServer(
            oauth2 ->
                oauth2
                    .authenticationManagerResolver(authenticationManagerResolver)
                    // Never reads the Authorization header of a gateway call.
                    .bearerTokenResolver(new GatewayAwareBearerTokenResolver())
                    // Invalid and expired tokens are rejected inside the resource-server filter,
                    // which would otherwise answer with its own body-less 401.
                    .authenticationEntryPoint(authenticationEntryPoint))
        // Before bearer-token authentication, so a gateway call is recognised, and on a TMF921
        // route authenticated, before any Authorization header could be read. Not a bean, so the
        // servlet container never runs it outside the chain.
        .addFilterBefore(
            new GatewayCallFilter(gatewayIdentity), BearerTokenAuthenticationFilter.class)
        // After exception translation, so a group refusal is answered by the access-denied
        // handling, and immediately before authorisation, so the routes see the resolved roles.
        .addFilterAfter(groupContextFilter, ExceptionTranslationFilter.class);

    SecurityFilterChain chain = http.build();
    groupAuthorizationStatus.markFilterRegistered();
    return chain;
  }

  /**
   * Declares the role rule of a read route once, for {@code GET} and {@code HEAD}. A method matcher
   * compares the method by name and never treats {@code HEAD} as {@code GET}, so a {@code HEAD}
   * would otherwise fall to the closing rule and need no listed role. Every {@code GET} rule is
   * declared through here.
   */
  private static void authorizeReads(
      AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry
          authorize,
      String path,
      String... roles) {
    authorize.requestMatchers(HttpMethod.GET, path).hasAnyRole(roles);
    authorize.requestMatchers(HttpMethod.HEAD, path).hasAnyRole(roles);
  }

  @Bean
  GroupContextFilter groupContextFilter(
      GroupPolicy policy,
      GroupEntryLookup entryLookup,
      GroupRoleResolver roleResolver,
      GroupAuthorityReplacer authorityReplacer,
      SecurityErrorResponseWriter responseWriter,
      IdMsAuditService auditService) {
    return new GroupContextFilter(
        policy, entryLookup, roleResolver, authorityReplacer, responseWriter, auditService);
  }

  /**
   * A {@code Filter} bean is registered with the servlet container on its own, which would run the
   * group check ahead of the whole security chain. The check belongs in the chain only.
   */
  @Bean
  FilterRegistrationBean<GroupContextFilter> groupContextFilterRegistration(
      GroupContextFilter groupContextFilter) {
    FilterRegistrationBean<GroupContextFilter> registration =
        new FilterRegistrationBean<>(groupContextFilter);
    registration.setEnabled(false);
    return registration;
  }

  /**
   * The normal decoder, on the local tier only ({@link SecurityTier}): a deployed tier has none, so
   * there a token whose {@code iss} is not a listed service name is refused. An unset or blank
   * secret, issuer or audience stops start-up, naming it. A configuration of its own, so the
   * decoder wiring can be started without the filter chain.
   */
  @Configuration(proxyBeanMethods = false)
  @Profile(SecurityTier.LOCAL)
  static class NormalDecoderConfiguration {

    @Bean
    JwtDecoder jwtDecoder(IntentSecurityProperties localTierProperties) {
      IntentSecurityProperties properties = localTierProperties.requireLocalTierSettings();
      SecretKey secretKey =
          new SecretKeySpec(properties.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
      NimbusJwtDecoder decoder =
          NimbusJwtDecoder.withSecretKey(secretKey).macAlgorithm(MacAlgorithm.HS256).build();
      OAuth2TokenValidator<Jwt> issuerAndTimestamp =
          JwtValidators.createDefaultWithIssuer(properties.issuer());
      // The default timestamp check allows a skew of 60 seconds but accepts a token with no exp.
      OAuth2TokenValidator<Jwt> expiry =
          jwt ->
              jwt.getExpiresAt() != null
                  ? OAuth2TokenValidatorResult.success()
                  : OAuth2TokenValidatorResult.failure(
                      new OAuth2Error(
                          OAuth2ErrorCodes.INVALID_TOKEN, "A token must carry exp", null));
      OAuth2TokenValidator<Jwt> audience =
          new JwtClaimValidator<List<String>>(
              "aud", audiences -> audiences != null && audiences.contains(properties.audience()));
      OAuth2TokenValidator<Jwt> subject =
          jwt ->
              UsableSubject.isUsable(rawSubject(jwt))
                  ? OAuth2TokenValidatorResult.success()
                  : OAuth2TokenValidatorResult.failure(
                      new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN));
      decoder.setJwtValidator(
          new DelegatingOAuth2TokenValidator<>(issuerAndTimestamp, expiry, audience, subject));
      return decoder;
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
  }

  /**
   * The one converter of both decoders, so the roles claim means the same for both. The claim named
   * by {@code intent.security.roles-claim} is a JSON array of strings: an absent claim, a {@code
   * null} one or an empty array holds no role, and any other shape, a single string included, makes
   * the token invalid. Each value is matched to a role without regard to the case of its ASCII
   * letters; a value that names no role becomes an authority no route rule lists.
   */
  @Bean
  JwtAuthenticationConverter jwtAuthenticationConverter(IntentSecurityProperties properties) {
    JwtAuthenticationConverter authenticationConverter = new JwtAuthenticationConverter();
    authenticationConverter.setJwtGrantedAuthoritiesConverter(
        jwt -> authoritiesFromRoles(jwt, properties.rolesClaim()));
    return authenticationConverter;
  }

  /**
   * The authorities of the roles claim. A claim of the wrong shape is an {@link
   * InvalidBearerTokenException}, which the resource-server filter answers through the entry point
   * as an invalid token.
   */
  static Collection<GrantedAuthority> authoritiesFromRoles(Jwt jwt, String rolesClaim) {
    Object rawRoles = jwt.getClaims().get(rolesClaim);
    if (rawRoles == null) {
      return List.of();
    }
    if (!(rawRoles instanceof Collection<?> collection)
        || !collection.stream().allMatch(String.class::isInstance)) {
      throw new InvalidBearerTokenException("The roles claim must be a JSON array of strings");
    }
    List<GrantedAuthority> authorities = new ArrayList<>(collection.size());
    for (Object role : collection) {
      authorities.add(new SimpleGrantedAuthority("ROLE_" + asciiUpperCase((String) role)));
    }
    return List.copyOf(authorities);
  }

  /**
   * Upper-cases the ASCII letters only, as the group header is lower-cased: a Unicode case mapping
   * would make a value spelled with a long s (U+017F) in place of the s name {@code busops}.
   */
  private static String asciiUpperCase(String value) {
    StringBuilder upper = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      upper.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
    }
    return upper.toString();
  }
}
