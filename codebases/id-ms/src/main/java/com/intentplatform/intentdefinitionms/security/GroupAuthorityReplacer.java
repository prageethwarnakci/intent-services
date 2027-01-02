package com.intentplatform.intentdefinitionms.security;

import java.util.Set;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/** Gives a token's authentication the roles the group check derived. A seam, for injection. */
public interface GroupAuthorityReplacer {

  /**
   * A copy of {@code authentication} whose authorities are {@code roles} in the {@code ROLE_<ROLE>}
   * form, with the same token, principal name and details.
   */
  JwtAuthenticationToken replace(JwtAuthenticationToken authentication, Set<String> roles);
}
