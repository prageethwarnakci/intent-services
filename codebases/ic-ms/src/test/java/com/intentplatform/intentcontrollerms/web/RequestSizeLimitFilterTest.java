package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.config.HttpRequestLimitProperties;
import com.intentplatform.intentcontrollerms.security.SecurityErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestSizeLimitFilterTest {

  private static SecurityErrorResponseWriter newErrorResponseWriter() {
    return new SecurityErrorResponseWriter(new ObjectMapper());
  }

  @Test
  void rejectsDeclaredBodiesAboveConfiguredLimit() throws Exception {
    RequestSizeLimitFilter filter =
        new RequestSizeLimitFilter(new HttpRequestLimitProperties(4), newErrorResponseWriter());
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/intentController/v5/intent");
    request.setContent("12345".getBytes(StandardCharsets.UTF_8));
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(413);
    assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
    assertThat(response.getCharacterEncoding()).isEqualToIgnoringCase("UTF-8");
    assertThat(response.getHeader("Content-Language")).isEqualTo("en-AU");
    assertThat(response.getHeader("X-Platform-Extension")).isEqualTo("false");
    assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    assertThat(response.getContentAsString())
        .contains("\"code\":\"PAYLOAD_TOO_LARGE\"")
        .contains("\"reason\":\"REQUEST_SIZE_LIMIT_EXCEEDED\"")
        .contains("\"status\":413")
        .contains("\"referenceError\":\"https://ime.example.com.au/errors/PAYLOAD_TOO_LARGE\"")
        .contains("\"@type\":\"Error\"");
    verify(chain, never()).doFilter(request, response);
  }

  @Test
  void rejectsOversizedBodyWhenContentLengthIsNotDeclared() throws Exception {
    RequestSizeLimitFilter filter =
        new RequestSizeLimitFilter(new HttpRequestLimitProperties(4), newErrorResponseWriter());
    byte[] oversizedBody = "123456789".getBytes(StandardCharsets.UTF_8);
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getContentLengthLong()).thenReturn(-1L);
    when(request.getInputStream())
        .thenReturn(new DelegatingServletInputStream(new ByteArrayInputStream(oversizedBody)));
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(413);
    assertThat(response.getContentAsString()).contains("PAYLOAD_TOO_LARGE");
    verify(chain, never()).doFilter(any(), any());
  }

  @Test
  void allowsBodyWithinLimitAndKeepsItReadableDownstream() throws Exception {
    RequestSizeLimitFilter filter =
        new RequestSizeLimitFilter(new HttpRequestLimitProperties(16), newErrorResponseWriter());
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/intentController/v5/intent");
    request.setContent("hello".getBytes(StandardCharsets.UTF_8));
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);

    filter.doFilter(request, response, chain);

    org.mockito.ArgumentCaptor<jakarta.servlet.ServletRequest> requestCaptor =
        org.mockito.ArgumentCaptor.forClass(jakarta.servlet.ServletRequest.class);
    verify(chain).doFilter(requestCaptor.capture(), any());
    byte[] downstreamBody = requestCaptor.getValue().getInputStream().readAllBytes();
    assertThat(new String(downstreamBody, StandardCharsets.UTF_8)).isEqualTo("hello");
  }
}
