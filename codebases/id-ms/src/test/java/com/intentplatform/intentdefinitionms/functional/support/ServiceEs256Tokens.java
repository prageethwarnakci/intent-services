package com.intentplatform.intentdefinitionms.functional.support;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPrivateKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mints ES256 service tokens, the form the deployed tiers verify with KMS public keys, for the
 * decoder tests. It sits beside {@link ServiceTestTokens}, which mints the HS256 tokens of the
 * local tier, and follows the same idea: a builder starts as a token the verifier accepts (claims
 * as {@link ServiceTestTokens}, header {@code alg} ES256 and a {@code kid} of the shape {@code
 * mrk-} plus 32 lower-case hexadecimal characters) and each method changes one thing.
 */
public final class ServiceEs256Tokens {

  /** A key id of the multi-Region shape. */
  public static final String KID_GREEN = "mrk-0123456789abcdef0123456789abcdef";

  /** A second key id of the same shape, for the key behind another alias. */
  public static final String KID_BLUE = "mrk-fedcba9876543210fedcba9876543210";

  private ServiceEs256Tokens() {}

  /** A fresh P-256 key pair, as KMS holds for an ECC_NIST_P256 signing key. */
  public static KeyPair newKeyPair() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
      generator.initialize(256);
      return generator.generateKeyPair();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A token signed by {@code signingKey}, issued by {@code service}, carrying {@code kid}. */
  public static Builder forService(String service, String kid, KeyPair signingKey) {
    return new Builder(service, kid, signingKey);
  }

  /** One ES256 service token under construction. */
  public static final class Builder {

    private final Map<String, Object> claims = new LinkedHashMap<>();
    private final ECPrivateKey privateKey;
    private String kid;
    private JWSAlgorithm algorithm = JWSAlgorithm.ES256;
    private byte[] hmacSecret;

    private Builder(String service, String kid, KeyPair signingKey) {
      this.kid = kid;
      this.privateKey = (ECPrivateKey) signingKey.getPrivate();
      Instant issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
      claims.put("iss", service);
      claims.put("sub", service);
      claims.put("aud", ServiceTestTokens.SERVICE_AUDIENCE);
      claims.put("roles", List.of("busops"));
      claims.put("iat", issuedAt.getEpochSecond());
      claims.put(
          "exp", issuedAt.plusSeconds(ServiceTestTokens.MAX_LIFETIME_SECONDS).getEpochSecond());
    }

    /** Sets {@code iss} only. */
    public Builder issuer(String issuer) {
      claims.put("iss", issuer);
      return this;
    }

    /** Sets {@code sub} only. */
    public Builder subject(String subject) {
      claims.put("sub", subject);
      return this;
    }

    /** Sets {@code aud} to a JSON array of these values. */
    public Builder audiences(List<String> audiences) {
      claims.put("aud", audiences);
      return this;
    }

    /** Sets {@code aud} to one JSON string. */
    public Builder audience(String audience) {
      claims.put("aud", audience);
      return this;
    }

    /** Sets {@code iat} to {@code epochSeconds}; {@code exp} stays as it was. */
    public Builder issuedAt(long epochSeconds) {
      claims.put("iat", epochSeconds);
      return this;
    }

    /** Sets {@code exp} to {@code epochSeconds}; {@code iat} stays as it was. */
    public Builder expiresAt(long epochSeconds) {
      claims.put("exp", epochSeconds);
      return this;
    }

    /** Sets {@code iat} to {@code epochSeconds} and {@code exp} to one hour after it. */
    public Builder issuedAtWithMaximumLifetime(long epochSeconds) {
      claims.put("iat", epochSeconds);
      claims.put("exp", epochSeconds + ServiceTestTokens.MAX_LIFETIME_SECONDS);
      return this;
    }

    /** Leaves out the claim {@code name}. */
    public Builder without(String name) {
      claims.remove(name);
      return this;
    }

    /** Sets one claim to a raw value. */
    public Builder claim(String name, Object value) {
      claims.put(name, value);
      return this;
    }

    /** Replaces the {@code kid} of the header. */
    public Builder kid(String kid) {
      this.kid = kid;
      return this;
    }

    /** Leaves the {@code kid} out of the header. */
    public Builder withoutKid() {
      this.kid = null;
      return this;
    }

    /** Signs with HS256 and this secret (at least 32 bytes) instead of ES256. */
    public Builder signedWithHmac(String secret) {
      this.algorithm = JWSAlgorithm.HS256;
      this.hmacSecret = secret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      return this;
    }

    /** The compact serialization. */
    public String build() {
      try {
        JWSHeader.Builder header = new JWSHeader.Builder(algorithm);
        if (kid != null) {
          header.keyID(kid);
        }
        JWSObject jws = new JWSObject(header.build(), new Payload(claims));
        jws.sign(hmacSecret != null ? new MACSigner(hmacSecret) : new ECDSASigner(privateKey));
        return jws.serialize();
      } catch (JOSEException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
