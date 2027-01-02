package com.intentplatform.intentcontrollerms.client;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Mints the short-lived Bearer JWT IC MS presents to ID MS's JWT resource server. This is a
 * temporary shared-static-secret trust mechanism (see {@link IdMsClientProperties}) -- both
 * services are configured with the same symmetric secret/issuer/audience out of band, rather than a
 * per-caller identity. It is intended to be replaced by mTLS-based service-to-service trust; see
 * ic-ms/ic_ms_specification.md section 26 and phase3-slice-03-audit-and-traceability.md's "gaps to
 * carry forward".
 */
@Component
class IdMsServiceTokenProvider {

  private static final ChronoUnit TOKEN_TTL_UNIT = ChronoUnit.MINUTES;
  private static final long TOKEN_TTL = 5;

  private final IdMsClientProperties properties;

  IdMsServiceTokenProvider(IdMsClientProperties properties) {
    this.properties = properties;
  }

  String currentToken() {
    Instant now = Instant.now();
    try {
      JWTClaimsSet claims =
          new JWTClaimsSet.Builder()
              .subject("ic-ms-service-account")
              .issuer(properties.serviceJwtIssuer())
              .audience(properties.serviceJwtAudience())
              .claim("roles", List.of(properties.serviceJwtRole()))
              .issueTime(Date.from(now))
              .expirationTime(Date.from(now.plus(TOKEN_TTL, TOKEN_TTL_UNIT)))
              .build();
      SignedJWT signedJwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
      signedJwt.sign(new MACSigner(properties.serviceJwtSecret().getBytes(StandardCharsets.UTF_8)));
      return signedJwt.serialize();
    } catch (JOSEException exception) {
      throw new IllegalStateException("Failed to sign the IC MS -> ID MS service JWT.", exception);
    }
  }
}
