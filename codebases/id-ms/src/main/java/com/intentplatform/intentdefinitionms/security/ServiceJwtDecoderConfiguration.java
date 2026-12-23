package com.intentplatform.intentdefinitionms.security;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
 * Chooses the decoder that verifies a bearer token by the token's {@code iss}. An {@code iss} that
 * is exactly a listed service name selects the service decoder; any other {@code iss} selects the
 * normal decoder, which is unchanged. {@code iss} is read only to make this choice; each decoder
 * then verifies the token for itself.
 *
 * <p>The service decoder checks, beyond the signature: {@code iss} equals {@code sub}; {@code aud}
 * is exactly one value, the service audience; {@code iat} is present; {@code exp} is present and
 * not past, with a clock skew of 60 seconds; and {@code exp} is at most one hour after {@code iat}.
 * A token with no {@code iat} is refused while its claims are read, before the validators run,
 * because the default claim conversion would otherwise supply an {@code iat} of one second before
 * {@code exp} and the lifetime limit could be bypassed by leaving the claim out. The decoder
 * verifies HS256 with {@code intent.security.jwt-secret}, the local key.
 *
 * <p>The service decoder is deliberately not a {@link JwtDecoder} bean: the context holds exactly
 * one, the normal decoder, and a second would make every by-type injection ambiguous. Both decoders
 * authenticate through a provider that uses the one {@link JwtAuthenticationConverter}, so the
 * roles claim means the same for both. Every failure is an authentication failure and ends in the
 * entry point of the resource-server filter.
 */
@Configuration
@EnableConfigurationProperties(ServiceJwtProperties.class)
class ServiceJwtDecoderConfiguration {

  /** The longest lifetime of a service token, {@code exp} minus {@code iat}. */
  private static final Duration MAX_LIFETIME = Duration.ofHours(1);

  private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

  @Bean
  JwtIssuerAuthenticationManagerResolver jwtIssuerAuthenticationManagerResolver(
      JwtDecoder normalDecoder,
      JwtAuthenticationConverter jwtAuthenticationConverter,
      IntentSecurityProperties securityProperties,
      ServiceJwtProperties serviceJwtProperties,
      ServiceIssuerNames serviceIssuerNames) {
    AuthenticationManager normal = managerOf(normalDecoder, jwtAuthenticationConverter);
    AuthenticationManager service =
        managerOf(
            serviceDecoder(securityProperties, serviceJwtProperties), jwtAuthenticationConverter);
    return new JwtIssuerAuthenticationManagerResolver(
        issuer -> issuer != null && serviceIssuerNames.names().contains(issuer) ? service : normal);
  }

  private static AuthenticationManager managerOf(
      JwtDecoder decoder, JwtAuthenticationConverter jwtAuthenticationConverter) {
    JwtAuthenticationProvider provider = new JwtAuthenticationProvider(decoder);
    provider.setJwtAuthenticationConverter(jwtAuthenticationConverter);
    return new ProviderManager(provider);
  }

  private static JwtDecoder serviceDecoder(
      IntentSecurityProperties securityProperties, ServiceJwtProperties serviceJwtProperties) {
    SecretKey secretKey =
        new SecretKeySpec(
            securityProperties.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withSecretKey(secretKey).macAlgorithm(MacAlgorithm.HS256).build();
    decoder.setClaimSetConverter(requireIssuedAt());
    JwtTimestampValidator timestamp = new JwtTimestampValidator(CLOCK_SKEW);
    timestamp.setAllowEmptyExpiryClaim(false);
    decoder.setJwtValidator(
        new DelegatingOAuth2TokenValidator<>(
            timestamp,
            issuerEqualsSubject(),
            audienceIsExactly(serviceJwtProperties.audience()),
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
