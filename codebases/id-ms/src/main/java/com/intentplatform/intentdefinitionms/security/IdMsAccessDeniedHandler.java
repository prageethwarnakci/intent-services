package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

@Component
public class IdMsAccessDeniedHandler implements AccessDeniedHandler {

  private final SecurityErrorResponseWriter responseWriter;
  private final IdMsAuditService auditService;

  public IdMsAccessDeniedHandler(
      SecurityErrorResponseWriter responseWriter, IdMsAuditService auditService) {
    this.responseWriter = responseWriter;
    this.auditService = auditService;
  }

  @Override
  public void handle(
      HttpServletRequest request,
      HttpServletResponse response,
      AccessDeniedException accessDeniedException)
      throws IOException, ServletException {
    // A group refusal carries its reason; every other denial is a role denial.
    String reason =
        accessDeniedException instanceof GroupAccessDeniedException groupDenial
            ? groupDenial.reason().name()
            : "INSUFFICIENT_ROLE";
    auditService.recordFailure(request, reason);
    auditService.completeDecision(request, HttpServletResponse.SC_FORBIDDEN);
    responseWriter.write(
        response,
        HttpServletResponse.SC_FORBIDDEN,
        "FORBIDDEN",
        reason,
        "The caller is not authorised to perform this operation.");
  }
}
