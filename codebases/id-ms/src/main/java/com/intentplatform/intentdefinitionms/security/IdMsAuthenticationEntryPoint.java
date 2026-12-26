package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.logging.LogValues;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

@Component
public class IdMsAuthenticationEntryPoint implements AuthenticationEntryPoint {

  private static final Logger log = LoggerFactory.getLogger(IdMsAuthenticationEntryPoint.class);

  private final SecurityErrorResponseWriter responseWriter;
  private final IdMsAuditService auditService;

  public IdMsAuthenticationEntryPoint(
      SecurityErrorResponseWriter responseWriter, IdMsAuditService auditService) {
    this.responseWriter = responseWriter;
    this.auditService = auditService;
  }

  @Override
  public void commence(
      HttpServletRequest request,
      HttpServletResponse response,
      AuthenticationException authException)
      throws IOException, ServletException {
    // The response body never exposes this to the caller (generic AUTHENTICATION_REQUIRED only),
    // but the reason (bad signature, wrong issuer/audience, expired, malformed) is otherwise
    // invisible -- this is the only place it's still available before Spring discards it.
    log.warn(
        "Authentication failed for {} {}: {}",
        request.getMethod(),
        LogValues.storable(request.getRequestURI()),
        authException.getMessage());
    auditService.recordFailure(request, "AUTHENTICATION_REQUIRED");
    // Plain challenge only: the JWT failure reason must not reach the caller.
    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    responseWriter.write(
        response,
        HttpServletResponse.SC_UNAUTHORIZED,
        "UNAUTHORIZED",
        "AUTHENTICATION_REQUIRED",
        "Authentication is required to access this resource.");
  }
}
