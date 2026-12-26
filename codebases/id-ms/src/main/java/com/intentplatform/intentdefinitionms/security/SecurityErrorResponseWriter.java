package com.intentplatform.intentdefinitionms.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.error.ApiErrorResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

@Component
public class SecurityErrorResponseWriter {

  private final ObjectMapper objectMapper;

  public SecurityErrorResponseWriter(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  public void write(
      HttpServletResponse response, int status, String code, String reason, String message)
      throws IOException {
    response.setStatus(status);
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.setCharacterEncoding("UTF-8");
    response.setHeader(HttpHeaders.CONTENT_LANGUAGE, "en-AU");
    response.setHeader("X-Platform-Extension", "true");
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    ApiErrorResponse body =
        new ApiErrorResponse(
            code, reason, message, status, "https://ime.example.com.au/errors/" + code, "Error");
    objectMapper.writeValue(response.getWriter(), body);
  }
}
