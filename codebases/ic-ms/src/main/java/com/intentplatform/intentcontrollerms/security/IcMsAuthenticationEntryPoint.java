package com.intentplatform.intentcontrollerms.security;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

@Component
public class IcMsAuthenticationEntryPoint implements AuthenticationEntryPoint {

  private static final Logger LOG = LoggerFactory.getLogger(IcMsAuthenticationEntryPoint.class);

  private final SecurityErrorResponseWriter responseWriter;

  public IcMsAuthenticationEntryPoint(SecurityErrorResponseWriter responseWriter) {
    this.responseWriter = responseWriter;
  }

  @Override
  public void commence(
      HttpServletRequest request,
      HttpServletResponse response,
      AuthenticationException authException)
      throws IOException, ServletException {
    LOG.warn(
        "Rejecting unauthenticated {} {} ({})",
        request.getMethod(),
        request.getRequestURI(),
        authException.getMessage());
    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, bearerChallenge(authException));
    responseWriter.write(
        response,
        HttpServletResponse.SC_UNAUTHORIZED,
        "UNAUTHORIZED",
        "AUTHENTICATION_REQUIRED",
        "Authentication is required to access this resource.");
  }

  /**
   * RFC 6750 section 3: a request that presented a bad (invalid, expired or malformed) token gets
   * error="invalid_token"; a request with no credentials gets a bare Bearer challenge. The
   * decoder's own message is never echoed.
   */
  private static String bearerChallenge(AuthenticationException authException) {
    return authException instanceof OAuth2AuthenticationException
        ? "Bearer error=\"invalid_token\""
        : "Bearer";
  }
}
