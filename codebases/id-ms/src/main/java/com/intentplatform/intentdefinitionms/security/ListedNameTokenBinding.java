package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Optional;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.stereotype.Component;

/**
 * A token is bound to a platform entry when its {@code sub} is listed in the entry's {@code
 * peerIdentities} and its {@code iss} equals its {@code sub}, both compared exactly. The {@code
 * iss} rule refuses a token of the normal decoder whose {@code sub} happens to be a listed name.
 *
 * <p>Both claims are read as text: {@code Jwt#getIssuer()} converts {@code iss} to a URL and fails
 * for a service name such as {@code ic-ms}.
 */
@Component
class ListedNameTokenBinding implements ServiceTokenBinding {

  @Override
  public Optional<String> boundName(GroupPolicy.Entry entry, Jwt token) {
    String subject = token.getClaimAsString(JwtClaimNames.SUB);
    if (subject == null || !subject.equals(token.getClaimAsString(JwtClaimNames.ISS))) {
      return Optional.empty();
    }
    return entry.peerIdentities().stream().filter(subject::equals).findFirst();
  }
}
