package com.intentplatform.intentdefinitionms.functional.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mints HS256 service tokens for the service-token decoder tests (OpenSpec change {@code
 * kms-signed-service-jwt}, slice S1). {@link FunctionalTestJwtSupport} cannot do this: it gives
 * every token the configured issuer, sets {@code iss} and {@code sub} together, and writes {@code
 * aud} as a single value.
 *
 * <p>A builder starts as a token that the service decoder accepts: {@code iss} and {@code sub} both
 * the service name, {@code aud} the single string {@link #SERVICE_AUDIENCE}, the role {@code
 * busops}, and a lifetime of exactly {@link #MAX_LIFETIME_SECONDS} seconds. Each method then
 * changes one claim and leaves the others as they are, so a test can say exactly which defect a
 * token carries. The claims are written as raw JSON values: a one-element {@link #audiences(List)}
 * list stays a JSON array, which a claims-set builder would collapse to a string.
 *
 * <p>The signing key is {@code intent.security.jwt-secret} of {@code
 * src/test/resources/application.yml}, the local key the service decoder verifies with on the
 * devbox.
 */
public final class ServiceTestTokens {

  /** The audience of a service token when {@code intent.security.service-jwt.audience} is unset. */
  public static final String SERVICE_AUDIENCE = "id-ms";

  /** The longest lifetime, {@code exp} minus {@code iat}, that the service decoder accepts. */
  public static final long MAX_LIFETIME_SECONDS = 3600;

  private static final String SECRET = "intent-definition-ms-test-secret-1234567890";

  /** At least 32 bytes, as the signer requires, and not the platform key. */
  private static final String WRONG_SECRET = "a-different-platform-secret-0987654321-zz";

  private ServiceTestTokens() {}

  /** A token that the service decoder accepts, issued and signed by {@code service}. */
  public static Builder forService(String service) {
    return new Builder(service);
  }

  /** One service token under construction; every method changes one claim and returns this. */
  public static final class Builder {

    private final Map<String, Object> claims = new LinkedHashMap<>();
    private String secret = SECRET;

    private Builder(String service) {
      Instant issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      claims.put("iss", service);
      claims.put("sub", service);
      claims.put("aud", SERVICE_AUDIENCE);
      claims.put("roles", List.of("busops"));
      claims.put("iat", issuedAt.getEpochSecond());
      claims.put("exp", issuedAt.plusSeconds(MAX_LIFETIME_SECONDS).getEpochSecond());
    }

    /** Sets {@code iss} only; {@code sub} stays as it was. */
    public Builder issuer(String issuer) {
      claims.put("iss", issuer);
      return this;
    }

    /** Removes {@code iss}; {@code sub} stays as it was. */
    public Builder withoutIssuer() {
      claims.remove("iss");
      return this;
    }

    /** Sets {@code iss} to the raw JSON value, for example a number; {@code sub} stays. */
    public Builder rawIssuer(Object issuer) {
      claims.put("iss", issuer);
      return this;
    }

    /** Sets {@code sub} only; {@code iss} stays as it was. */
    public Builder subject(String subject) {
      claims.put("sub", subject);
      return this;
    }

    public Builder withoutSubject() {
      claims.remove("sub");
      return this;
    }

    /** {@code aud} as one JSON string. */
    public Builder audience(String audience) {
      claims.put("aud", audience);
      return this;
    }

    /** {@code aud} as a JSON array, even when it holds one value. */
    public Builder audiences(List<String> audiences) {
      claims.put("aud", List.copyOf(audiences));
      return this;
    }

    public Builder withoutAudience() {
      claims.remove("aud");
      return this;
    }

    public Builder roles(List<String> roles) {
      claims.put("roles", List.copyOf(roles));
      return this;
    }

    public Builder issuedAt(Instant issuedAt) {
      claims.put("iat", issuedAt.getEpochSecond());
      return this;
    }

    public Builder expiresAt(Instant expiresAt) {
      claims.put("exp", expiresAt.getEpochSecond());
      return this;
    }

    public Builder withoutExpiry() {
      claims.remove("exp");
      return this;
    }

    public Builder withoutIssuedAt() {
      claims.remove("iat");
      return this;
    }

    /** Signs with a key that the platform does not hold, so the signature does not verify. */
    public Builder signedWithWrongKey() {
      secret = WRONG_SECRET;
      return this;
    }

    public String build() {
      JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
      try {
        jws.sign(new MACSigner(secret));
      } catch (JOSEException e) {
        throw new IllegalStateException("Failed to sign service test JWT", e);
      }
      return jws.serialize();
    }
  }
}
