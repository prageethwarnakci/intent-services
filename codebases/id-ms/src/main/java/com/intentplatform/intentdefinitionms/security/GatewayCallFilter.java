package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.logging.LogValues;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Recognises a gateway call (ID MS Specification section 3.15, Gateway call; ID-AC-142). It runs in
 * the security chain before bearer-token authentication and is not registered with the servlet
 * container.
 *
 * <p>A request is a gateway call when it carries {@code X-Forwarded-Client-Cert} exactly once and
 * that value names exactly one peer ({@link ForwardedClientCertHeader}) whose URI is the configured
 * gateway identity. A header that is absent, repeated, unreadable or holds more than one element is
 * not a gateway call, and the request goes on as a token call, unchanged.
 *
 * <p>A gateway call is marked on the request, so {@link GatewayAwareBearerTokenResolver} never
 * reads its {@code Authorization} header; this filter logs only that one was present. On a route at
 * or below {@code /tmf-api/intentManagement/v5} the call is authenticated as a {@link
 * GatewayCallAuthentication}. On every other route it stays unauthenticated, so a route that needs
 * a token answers {@code 401} whatever the call carries, and {@code GET /health}, {@code GET
 * /ready} and the error route are served as for any caller.
 */
final class GatewayCallFilter extends OncePerRequestFilter {

  /** The request attribute that marks a gateway call. */
  static final String GATEWAY_CALL_ATTRIBUTE = GatewayCallFilter.class.getName() + ".GATEWAY_CALL";

  /** The routes on which a gateway call needs no token: the TMF921 base path and below. */
  static final RequestMatcher TMF_ROUTES =
      PathPatternRequestMatcher.withDefaults().matcher("/tmf-api/intentManagement/v5/**");

  private static final Logger log = LoggerFactory.getLogger(GatewayCallFilter.class);

  private final GatewayIdentity gatewayIdentity;
  private final SecurityContextHolderStrategy contextHolderStrategy =
      SecurityContextHolder.getContextHolderStrategy();

  GatewayCallFilter(GatewayIdentity gatewayIdentity) {
    this.gatewayIdentity = gatewayIdentity;
  }

  /** Whether the request was recognised as a gateway call. */
  static boolean isGatewayCall(HttpServletRequest request) {
    return Boolean.TRUE.equals(request.getAttribute(GATEWAY_CALL_ATTRIBUTE));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    Optional<String> identity = gatewayIdentity.value();
    if (identity.isEmpty() || !namesTheGateway(request)) {
      filterChain.doFilter(request, response);
      return;
    }
    request.setAttribute(GATEWAY_CALL_ATTRIBUTE, Boolean.TRUE);
    if (carriesAuthorizationHeader(request)) {
      log.info(
          "Gateway call for {} {}: an Authorization header was present and was not read",
          request.getMethod(),
          LogValues.storable(request.getRequestURI()));
    }
    if (TMF_ROUTES.matches(request)) {
      SecurityContext context = contextHolderStrategy.createEmptyContext();
      context.setAuthentication(new GatewayCallAuthentication(identity.get()));
      contextHolderStrategy.setContext(context);
    }
    filterChain.doFilter(request, response);
  }

  private boolean namesTheGateway(HttpServletRequest request) {
    List<String> values;
    try {
      Enumeration<String> headers = request.getHeaders(ForwardedClientCertHeader.NAME);
      values = headers == null ? List.of() : Collections.list(headers);
    } catch (RequestRejectedException rejected) {
      // The request firewall refuses a value holding a character outside its allowed set: the
      // header is unreadable. The rejection's message holds the value, so it is not logged.
      return false;
    }
    return values.size() == 1
        && ForwardedClientCertHeader.uriOfSingleElement(values.get(0))
            .filter(gatewayIdentity::isExactly)
            .isPresent();
  }

  /** Looks at the header names only, so the value of the header is never taken. */
  private static boolean carriesAuthorizationHeader(HttpServletRequest request) {
    Enumeration<String> names = request.getHeaderNames();
    if (names == null) {
      return false;
    }
    while (names.hasMoreElements()) {
      if (HttpHeaders.AUTHORIZATION.equalsIgnoreCase(names.nextElement())) {
        return true;
      }
    }
    return false;
  }
}
