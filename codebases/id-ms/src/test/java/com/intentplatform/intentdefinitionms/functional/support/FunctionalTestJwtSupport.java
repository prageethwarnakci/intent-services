package com.intentplatform.intentdefinitionms.functional.support;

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
 * Mints HS256-signed test JWTs in-process, matching the claim shape used by {@code
 * codebases/id-ms/scripts/generate-test-jwt.mjs} ({@code roles}, {@code iss}, {@code aud}, {@code
 * sub}, {@code preferred_username}) and the secret/issuer/audience already configured in {@code
 * src/test/resources/application.yml}. Kept in sync with the Node script deliberately -- a future
 * role-model change should update both.
 */
public final class FunctionalTestJwtSupport {

  private static final String SECRET = "intent-definition-ms-test-secret-1234567890";
  private static final String ISSUER = "https://example-oex.test";
  private static final String AUDIENCE = "intent-definition-ms";

  private FunctionalTestJwtSupport() {}

  public static String busopsToken() {
    return token(List.of("busops"));
  }

  public static String devopsToken() {
    return token(List.of("devops"));
  }

  public static String hubopsToken() {
    return token(List.of("hubops"));
  }

  /** A caller with a role that never satisfies {@code busops}/{@code devops}/{@code hubops}. */
  public static String negativeToken() {
    return token(List.of("readonly"));
  }

  public static String token(List<String> roles) {
    return token(roles, ISSUER, AUDIENCE, Instant.now().plusSeconds(3600));
  }

  /** A token for the given roles whose {@code sub} is exactly {@code subject}. */
  public static String token(List<String> roles, String subject) {
    return mint(roles, subject, ISSUER, AUDIENCE, Instant.now().plusSeconds(3600));
  }

  /** A validly signed token for the given roles that carries no {@code sub} claim at all. */
  public static String tokenWithoutSubject(List<String> roles) {
    return mint(roles, null, ISSUER, AUDIENCE, Instant.now().plusSeconds(3600));
  }

  /**
   * A validly signed token whose {@code sub} claim is written as the raw JSON value {@code
   * rawSubject}: {@code null} gives a JSON null, and a {@link Boolean}, {@link List} or {@link Map}
   * gives that JSON type. Use {@link #tokenWithoutSubject(List)} for an absent claim.
   */
  public static String tokenWithRawSubject(List<String> roles, Object rawSubject) {
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", ISSUER);
    claims.put("aud", AUDIENCE);
    claims.put("roles", roles);
    claims.put("sub", rawSubject);
    claims.put("iat", Instant.now().getEpochSecond());
    claims.put("exp", Instant.now().plusSeconds(3600).getEpochSecond());
    JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
    try {
      jws.sign(new MACSigner(SECRET));
    } catch (JOSEException e) {
      throw new IllegalStateException("Failed to sign functional test JWT", e);
    }
    return jws.serialize();
  }

  public static String token(
      List<String> roles, String issuer, String audience, Instant expiration) {
    return mint(
        roles, "functional-tester-" + String.join("-", roles), issuer, audience, expiration);
  }

  private static String mint(
      List<String> roles, String subject, String issuer, String audience, Instant expiration) {
    JWTClaimsSet.Builder claims =
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .audience(audience)
            .claim("roles", roles)
            .issueTime(Date.from(Instant.now()))
            .expirationTime(Date.from(expiration));
    if (subject != null) {
      claims.subject(subject).claim("preferred_username", subject);
    }
    JWTClaimsSet claimsSet = claims.build();
    SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claimsSet);
    try {
      jwt.sign(new MACSigner(SECRET));
    } catch (JOSEException e) {
      throw new IllegalStateException("Failed to sign functional test JWT", e);
    }
    return jwt.serialize();
  }
}
