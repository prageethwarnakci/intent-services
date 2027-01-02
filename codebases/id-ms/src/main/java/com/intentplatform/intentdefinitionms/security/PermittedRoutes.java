package com.intentplatform.intentdefinitionms.security;

import org.springframework.http.HttpMethod;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * The one definition of the routes the security rules permit without a token: {@code GET /health},
 * {@code GET /ready} and the error dispatch. The permit rule and the group-context check both use
 * this matcher, so the check can never skip a route the rules do not permit.
 */
final class PermittedRoutes {

  static final RequestMatcher MATCHER =
      new OrRequestMatcher(
          PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/health"),
          PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET, "/ready"),
          PathPatternRequestMatcher.withDefaults().matcher("/error"));

  private PermittedRoutes() {}
}
