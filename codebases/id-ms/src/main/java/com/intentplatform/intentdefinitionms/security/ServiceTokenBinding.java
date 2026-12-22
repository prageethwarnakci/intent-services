package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Optional;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Says whether a platform entry may be honoured for a token (ADR-021 section 13.1 item 4). A seam,
 * so a failure in the check can be injected.
 */
public interface ServiceTokenBinding {

  /**
   * The name in the entry's {@code peerIdentities} that {@code token} is bound to; empty when the
   * token is not bound to the entry, which is then not honoured.
   *
   * @param entry an entry marked {@code platform: true}
   * @param token the verified bearer token of the request
   */
  Optional<String> boundName(GroupPolicy.Entry entry, Jwt token);
}
