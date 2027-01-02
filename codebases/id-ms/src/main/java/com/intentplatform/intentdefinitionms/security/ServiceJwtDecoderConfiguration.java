package com.intentplatform.intentdefinitionms.security;

import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerAuthenticationManagerResolver;

/**
 * The decoders that verify a bearer token, per tier (see {@link SecurityTier}), and the choice
 * between them by the token's {@code iss}. An {@code iss} that is exactly a listed service name
 * selects the service decoder. Any other {@code iss} selects the normal decoder on the local tier;
 * a deployed tier has no normal decoder, so there such a token is refused. {@code iss} is read only
 * to make this choice; each decoder then verifies the token for itself.
 *
 * <p>The service decoder checks the signature and then: {@code iss} equals {@code sub}; {@code aud}
 * is exactly one value, the service audience; {@code iat} is present and not more than the clock
 * skew of 60 seconds ahead of the clock; {@code exp} is present and not past, with the same skew;
 * and {@code exp} is at most one hour after {@code iat}. A token with no {@code iat} is refused
 * while its claims are read, before the validators run, because the default claim conversion would
 * otherwise supply an {@code iat} of one second before {@code exp} and the lifetime limit could be
 * bypassed by leaving the claim out. The signature is checked with the locally configured HS256 key
 * ({@code intent.security.jwt-secret}) on the local tier, and as ES256 with the public key for the
 * token's {@code kid} on a deployed tier.
 *
 * <p>The service decoder is deliberately not a {@link JwtDecoder} bean: on the local tier the
 * context holds exactly one, the normal decoder, and a second would make every by-type injection
 * ambiguous; on a deployed tier it holds none. Both decoders authenticate through a provider that
 * uses the one {@link JwtAuthenticationConverter}, so the roles claim means the same for both.
 * Every failure is an authentication failure and ends in the entry point of the resource-server
 * filter.
 *
 * <p>A local-tier profile active with any other profile stops start-up ({@link
 * SecurityTierProfileGuard}), so the tier is never ambiguous.
 */
@Configuration
@EnableConfigurationProperties(ServiceJwtProperties.class)
@Import(SecurityTierProfileGuard.class)
class ServiceJwtDecoderConfiguration {

  /** The longest lifetime of a service token, {@code exp} minus {@code iat}. */
  private static final Duration MAX_LIFETIME = Duration.ofHours(1);

  private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

  /**
   * The local devbox, the local kind cluster and a process with no profile: a service decoder with
   * the locally configured HS256 key, and the normal decoder of {@link SecurityConfig} for every
   * other {@code iss}. The secret, the issuer and the audience must be set; an unset or blank one
   * stops start-up.
   */
  @Configuration(proxyBeanMethods = false)
  @Profile(SecurityTier.LOCAL)
  static class LocalTier {

    @Bean
    JwtIssuerAuthenticationManagerResolver jwtIssuerAuthenticationManagerResolver(
        JwtDecoder normalDecoder,
        JwtAuthenticationConverter jwtAuthenticationConverter,
        IntentSecurityProperties securityProperties,
        ServiceJwtProperties serviceJwtProperties,
        ServiceIssuerNames serviceIssuerNames) {
      JwtDecoder service =
          localServiceDecoder(securityProperties.requireLocalTierSettings(), serviceJwtProperties);
      return resolver(
          managerOf(service, jwtAuthenticationConverter),
          managerOf(normalDecoder, jwtAuthenticationConverter),
          serviceIssuerNames);
    }
  }

  /**
   * Every deployed tier: a service decoder that verifies ES256 with the public key for the token's
   * {@code kid}, and no normal decoder. No local key is read, so none needs to be set.
   */
  @Configuration(proxyBeanMethods = false)
  @Profile(SecurityTier.DEPLOYED)
  static class DeployedTier {

    /**
     * The bounds on the key lookups, over the key source. It is not itself a key source bean, so
     * the key source stays the only one.
     */
    @Bean
    ServiceKeyLookupGate serviceKeyLookupGate(
        ServicePublicKeySource servicePublicKeySource,
        ServiceJwtProperties serviceJwtProperties,
        ServiceKeyMetrics serviceKeyMetrics) {
      return ServiceKeyLookupGate.of(
          servicePublicKeySource, serviceJwtProperties, serviceKeyMetrics);
    }

    /**
     * The key cache asks the key source through the lookup gate, and only on a miss; the gate
     * caches a found key before it releases the lookup. The cache counts in {@code
     * serviceKeyMetrics} the misses of a {@code kid} set aside, which never reach the gate.
     */
    @Bean
    ServiceKeyCache serviceKeyCache(
        ServiceKeyLookupGate serviceKeyLookupGate, ServiceKeyMetrics serviceKeyMetrics) {
      return new ServiceKeyCache(serviceKeyLookupGate, serviceKeyMetrics);
    }

    @Bean
    JwtIssuerAuthenticationManagerResolver jwtIssuerAuthenticationManagerResolver(
        ServiceKeyProvider serviceKeyProvider,
        JwtAuthenticationConverter jwtAuthenticationConverter,
        ServiceJwtProperties serviceJwtProperties,
        ServiceIssuerNames serviceIssuerNames) {
      JwtDecoder service = deployedServiceDecoder(serviceKeyProvider, serviceJwtProperties);
      return resolver(managerOf(service, jwtAuthenticationConverter), null, serviceIssuerNames);
    }
  }

  /**
   * Chooses the service manager for a listed {@code iss} and otherwise {@code normal}. A {@code
   * null} manager, the answer on a deployed tier for an {@code iss} that is not listed, makes the
   * resolver refuse the token as an invalid bearer token.
   */
  private static JwtIssuerAuthenticationManagerResolver resolver(
      AuthenticationManager service,
      AuthenticationManager normal,
      ServiceIssuerNames serviceIssuerNames) {
    return new JwtIssuerAuthenticationManagerResolver(
        issuer -> issuer != null && serviceIssuerNames.names().contains(issuer) ? service : normal);
  }

  private static AuthenticationManager managerOf(
      JwtDecoder decoder, JwtAuthenticationConverter jwtAuthenticationConverter) {
    JwtAuthenticationProvider provider = new JwtAuthenticationProvider(decoder);
    provider.setJwtAuthenticationConverter(jwtAuthenticationConverter);
    return new ProviderManager(provider);
  }

  /** The service decoder of the local tier: HS256 with the locally configured key. */
  private static JwtDecoder localServiceDecoder(
      IntentSecurityProperties securityProperties, ServiceJwtProperties serviceJwtProperties) {
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withSecretKey(hmacKey(securityProperties.jwtSecret()))
            .macAlgorithm(MacAlgorithm.HS256)
            .build();
    return withServiceClaimRules(decoder, serviceJwtProperties.audience());
  }

  /**
   * The service decoder of a deployed tier: ES256 only, with the key {@link
   * ServiceTokenKeySelector} chooses for the token's {@code kid}. The claims are checked by the
   * service claim rules alone, as the builder of the local decoder leaves them, so the processor's
   * own claims check is off.
   */
  private static JwtDecoder deployedServiceDecoder(
      ServiceKeyProvider serviceKeyProvider, ServiceJwtProperties serviceJwtProperties) {
    DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
    processor.setJWSKeySelector(new ServiceTokenKeySelector(serviceKeyProvider));
    processor.setJWTClaimsSetVerifier((claims, context) -> {});
    return withServiceClaimRules(new NimbusJwtDecoder(processor), serviceJwtProperties.audience());
  }

  private static SecretKey hmacKey(String secret) {
    return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
  }

  /** Applies the claim rules of a service token, the same on every tier. */
  private static JwtDecoder withServiceClaimRules(NimbusJwtDecoder decoder, String audience) {
    Clock clock = Clock.systemUTC();
    decoder.setClaimSetConverter(requireIssuedAt());
    JwtTimestampValidator timestamp = new JwtTimestampValidator(CLOCK_SKEW);
    timestamp.setAllowEmptyExpiryClaim(false);
    timestamp.setClock(clock);
    decoder.setJwtValidator(
        new DelegatingOAuth2TokenValidator<>(
            timestamp,
            issuedAtNotAhead(clock),
            issuerEqualsSubject(),
            audienceIsExactly(audience),
            lifetimeWithinLimit()));
    return decoder;
  }

  /**
   * Refuses a token whose raw claims carry no {@code iat}, and otherwise applies the default claim
   * conversion unchanged. Without this the default conversion fills a missing {@code iat} in as
   * {@code exp} minus one second, so {@link #lifetimeWithinLimit()} would measure one second for
   * any such token. The failure is a {@link BadJwtException}, which the resource-server provider
   * turns into an authentication failure that ends in the entry point.
   */
  private static Converter<Map<String, Object>, Map<String, Object>> requireIssuedAt() {
    Converter<Map<String, Object>, Map<String, Object>> defaults =
        MappedJwtClaimSetConverter.withDefaults(Map.of());
    return claims -> {
      if (claims.get(JwtClaimNames.IAT) == null) {
        throw new BadJwtException("A service token must carry iat");
      }
      return defaults.convert(claims);
    };
  }

  /**
   * Refuses a token whose {@code iat} is more than the clock skew ahead of the clock, so that, with
   * {@code exp} at most one hour after {@code iat}, no token is accepted for more than one hour
   * plus twice the skew.
   */
  private static OAuth2TokenValidator<Jwt> issuedAtNotAhead(Clock clock) {
    return jwt -> {
      Instant issuedAt = jwt.getIssuedAt();
      return issuedAt != null && !issuedAt.isAfter(clock.instant().plus(CLOCK_SKEW))
          ? OAuth2TokenValidatorResult.success()
          : invalid("A service token's iat must not be more than 60 seconds ahead of the clock");
    };
  }

  /**
   * Reads both claims as text. {@code Jwt#getIssuer()} is not used: it converts {@code iss} to a
   * URL and fails for a service name such as {@code ic-ms}.
   */
  private static OAuth2TokenValidator<Jwt> issuerEqualsSubject() {
    return jwt -> {
      String issuer = jwt.getClaimAsString(JwtClaimNames.ISS);
      String subject = jwt.getClaimAsString(JwtClaimNames.SUB);
      return issuer != null && issuer.equals(subject)
          ? OAuth2TokenValidatorResult.success()
          : invalid("A service token's iss must equal its sub");
    };
  }

  private static OAuth2TokenValidator<Jwt> audienceIsExactly(String audience) {
    List<String> expected = List.of(audience);
    return jwt ->
        expected.equals(jwt.getAudience())
            ? OAuth2TokenValidatorResult.success()
            : invalid("A service token's aud must be exactly " + audience);
  }

  /**
   * Refuses a token that lives more than one hour. A token with no {@code iat} never reaches this
   * check: {@link #requireIssuedAt()} refuses it while the claims are read. The null checks keep
   * this validator fail-closed if it is ever paired with a decoder that does not apply that rule.
   */
  private static OAuth2TokenValidator<Jwt> lifetimeWithinLimit() {
    return jwt -> {
      Instant issuedAt = jwt.getIssuedAt();
      Instant expiresAt = jwt.getExpiresAt();
      return issuedAt != null
              && expiresAt != null
              && Duration.between(issuedAt, expiresAt).compareTo(MAX_LIFETIME) <= 0
          ? OAuth2TokenValidatorResult.success()
          : invalid("A service token's exp must be at most one hour after its iat");
    };
  }

  private static OAuth2TokenValidatorResult invalid(String description) {
    return OAuth2TokenValidatorResult.failure(
        new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, description, null));
  }
}
