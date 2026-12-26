package com.intentplatform.intentdefinitionms.functional.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/**
 * Tokens for the group tests that {@link FunctionalTestJwtSupport} cannot mint: one whose {@code
 * roles} claim is absent altogether, and one whose {@code roles} claim is as long as a test needs.
 * The secret, issuer and audience are those of {@code src/test/resources/application.yml}, as in
 * {@link FunctionalTestJwtSupport}.
 */
public final class GroupTestTokens {

  private static final String SECRET = "intent-definition-ms-test-secret-1234567890";
  private static final String ISSUER = "https://example-oex.test";
  private static final String AUDIENCE = "intent-definition-ms";

  private GroupTestTokens() {}

  /** A token with the given roles claim and the given {@code sub}. */
  public static String withRoles(List<String> roles, String subject) {
    return FunctionalTestJwtSupport.token(roles, subject);
  }

  /** A token whose roles claim is the empty list: a caller that holds no role of its own. */
  public static String withEmptyRoles(String subject) {
    return FunctionalTestJwtSupport.token(List.of(), subject);
  }

  /** A validly signed token that has no roles claim at all. */
  public static String withoutRolesClaim(String subject) {
    JWTClaimsSet claims =
        new JWTClaimsSet.Builder()
            .issuer(ISSUER)
            .audience(AUDIENCE)
            .subject(subject)
            .issueTime(Date.from(Instant.now()))
            .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
            .build();
    SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
    try {
      jwt.sign(new MACSigner(SECRET));
    } catch (JOSEException e) {
      throw new IllegalStateException("Failed to sign group test JWT", e);
    }
    return jwt.serialize();
  }
}
