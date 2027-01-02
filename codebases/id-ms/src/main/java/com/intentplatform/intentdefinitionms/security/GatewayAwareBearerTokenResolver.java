package com.intentplatform.intentdefinitionms.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;

/**
 * The bearer token of a request, as the resource server reads it by default, except on a gateway
 * call ({@link GatewayCallFilter}): there the {@code Authorization} header is never read, so a
 * valid, an invalid or an absent one gives the same answer (ID MS Specification section 3.15,
 * Gateway call).
 */
final class GatewayAwareBearerTokenResolver implements BearerTokenResolver {

  private final BearerTokenResolver delegate = new DefaultBearerTokenResolver();

  @Override
  public String resolve(HttpServletRequest request) {
    return GatewayCallFilter.isGatewayCall(request) ? null : delegate.resolve(request);
  }
}
