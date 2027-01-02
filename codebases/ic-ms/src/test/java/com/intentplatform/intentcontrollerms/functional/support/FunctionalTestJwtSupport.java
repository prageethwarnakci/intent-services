package com.intentplatform.intentcontrollerms.functional.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mints HS256 JWTs in-process for the functional suite, matching the claim shape ({@code roles},
 * {@code iss}, {@code aud}, {@code sub}, {@code preferred_username}) that {@code
 * codebases/ic-ms/scripts/generate-test-jwt.mjs} produces for manual/deployment-time testing, and
 * the same secret/issuer/audience already configured for {@code test}-profile in {@code
 * src/test/resources/application.yml}. Kept dependency-free of Node.js so the functional suite runs
 * entirely via {@code ./mvnw test}.
 */
public final class FunctionalTestJwtSupport {

  public static final String SECRET = "intent-controller-ms-test-secret-1234567890";
  public static final String ISSUER = "https://example-oex.test";
  public static final String AUDIENCE = "intent-controller-ms";

  private FunctionalTestJwtSupport() {}

  public static String busopsToken() {
    return token(List.of("busops"));
  }

  public static String hubopsToken() {
    return token(List.of("hubops"));
  }

  public static String devopsToken() {
    return token(List.of("devops"));
  }

  /** A {@code hubops} caller whose token {@code sub} claim is exactly {@code subject}. */
  public static String hubopsToken(String subject) {
    return tokenForSubject(List.of("hubops"), subject);
  }

  /** A {@code devops} caller whose token {@code sub} claim is exactly {@code subject}. */
  public static String devopsToken(String subject) {
    return tokenForSubject(List.of("devops"), subject);
  }

  /**
   * A validly signed token with the given roles whose {@code sub} claim is exactly {@code subject}.
   */
  public static String tokenForSubject(List<String> roles, String subject) {
    return tokenWithRawSubject(roles, subject, true);
  }

  /** A validly signed token with the given roles and no {@code sub} claim at all. */
  public static String tokenWithoutSubject(List<String> roles) {
    return tokenWithRawSubject(roles, null, false);
  }

  /**
   * A validly signed token with the given roles whose {@code sub} claim is {@code subValue} of any
   * JSON type: a string, {@code null} (JSON null), a number, a boolean, a list or a map. When
   * {@code includeSub} is false the claim is left out entirely.
   */
  public static String tokenWithRawSubject(
      List<String> roles, Object subValue, boolean includeSub) {
    try {
      Map<String, Object> claims = new LinkedHashMap<>();
      if (includeSub) {
        claims.put("sub", subValue);
      }
      claims.put("preferred_username", "tester-raw-sub");
      claims.put("iss", ISSUER);
      claims.put("aud", AUDIENCE);
      claims.put("roles", roles);
      claims.put("iat", Instant.now().getEpochSecond());
      claims.put("exp", Instant.now().plusSeconds(3600).getEpochSecond());
      JWSObject jws =
          new JWSObject(
              new JWSHeader(JWSAlgorithm.HS256),
              new Payload(new ObjectMapper().writeValueAsString(claims)));
      jws.sign(new MACSigner(SECRET));
      return jws.serialize();
    } catch (JOSEException | JsonProcessingException exception) {
      throw new IllegalStateException("Failed to sign a functional-test JWT.", exception);
    }
  }

  /** A caller with a valid, signed token but no role granting any governed permission. */
  public static String noGovernanceRoleToken() {
    return token(List.of("readonly"));
  }

  public static String token(List<String> roles) {
    return token(roles, ISSUER, AUDIENCE, Instant.now().plusSeconds(3600));
  }

  public static String tokenWithWrongIssuer(List<String> roles) {
    return token(
        roles, "https://untrusted-issuer.example", AUDIENCE, Instant.now().plusSeconds(3600));
  }

  public static String expiredToken(List<String> roles) {
    return token(roles, ISSUER, AUDIENCE, Instant.now().minusSeconds(60));
  }

  private static String token(
      List<String> roles, String issuer, String audience, Instant expiration) {
    try {
      String subject = "tester-" + String.join("-", roles.isEmpty() ? List.of("none") : roles);
      JWTClaimsSet claims =
          new JWTClaimsSet.Builder()
              .subject(subject)
              .claim("preferred_username", subject)
              .issuer(issuer)
              .audience(audience)
              .claim("roles", roles)
              .issueTime(Date.from(Instant.now()))
              .expirationTime(Date.from(expiration))
              .build();
      SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
      jwt.sign(new MACSigner(SECRET));
      return jwt.serialize();
    } catch (JOSEException exception) {
      throw new IllegalStateException("Failed to sign a functional-test JWT.", exception);
    }
  }
}
