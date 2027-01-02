package com.intentplatform.intentcontrollerms.security;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

@Component
public class IcMsAccessDeniedHandler implements AccessDeniedHandler {

  private static final Logger LOG = LoggerFactory.getLogger(IcMsAccessDeniedHandler.class);

  private final SecurityErrorResponseWriter responseWriter;

  public IcMsAccessDeniedHandler(SecurityErrorResponseWriter responseWriter) {
    this.responseWriter = responseWriter;
  }

  @Override
  public void handle(
      HttpServletRequest request,
      HttpServletResponse response,
      AccessDeniedException accessDeniedException)
      throws IOException, ServletException {
    LOG.warn(
        "Rejecting insufficiently-authorised {} {} ({})",
        request.getMethod(),
        request.getRequestURI(),
        accessDeniedException.getMessage());
    responseWriter.write(
        response,
        HttpServletResponse.SC_FORBIDDEN,
        "FORBIDDEN",
        "INSUFFICIENT_ROLE",
        "The caller is not authorised to perform this operation.");
  }
}
