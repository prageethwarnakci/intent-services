package com.intentplatform.intentdefinitionms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.config.HttpRequestLimitProperties;
import com.intentplatform.intentdefinitionms.security.SecurityErrorResponseWriter;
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
        new MockHttpServletRequest("POST", "/intentManagement/v5/intentSpecification");
    request.setContent("12345".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);

    filter.doFilter(request, response, chain);

    assertThat(response.getStatus()).isEqualTo(413);
    // Task 103: the 413 envelope must exactly match SecurityErrorResponseWriter's shape, the
    // same one used by the 401/403 security paths, instead of a separately hand-rolled one.
    assertThat(response.getContentType()).isEqualTo("application/json;charset=UTF-8");
    assertThat(response.getCharacterEncoding()).isEqualToIgnoringCase("UTF-8");
    assertThat(response.getHeader("Content-Language")).isEqualTo("en-AU");
    assertThat(response.getHeader("X-Platform-Extension")).isEqualTo("true");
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
        new MockHttpServletRequest("POST", "/intentManagement/v5/intentSpecification");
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

  // Gap 6 decision 4 (spec 4.6): the default maximum request body is 1 MiB (1,048,576 bytes),
  // an unset or non-positive configured value falls back to it, and the boundary is inclusive.

  @Test
  void defaultMaximumRequestBodyIsOneMebibyte() {
    assertThat(new HttpRequestLimitProperties(0).maxRequestBytes()).isEqualTo(1_048_576L);
    assertThat(new HttpRequestLimitProperties(-1).maxRequestBytes()).isEqualTo(1_048_576L);
    assertThat(new HttpRequestLimitProperties(2048).maxRequestBytes()).isEqualTo(2048L);
  }

  @Test
  void declaredBodyExactlyAtTheDefaultLimitPassesAndOneByteOverIsRejected() throws Exception {
    RequestSizeLimitFilter filter =
        new RequestSizeLimitFilter(new HttpRequestLimitProperties(0), newErrorResponseWriter());

    MockHttpServletRequest atLimit =
        new MockHttpServletRequest("POST", "/intentManagement/v5/intentSpecification");
    atLimit.setContent(new byte[1_048_576]);
    MockHttpServletResponse okResponse = new MockHttpServletResponse();
    FilterChain okChain = mock(FilterChain.class);
    filter.doFilter(atLimit, okResponse, okChain);
    verify(okChain).doFilter(any(), any());
    assertThat(okResponse.getStatus()).isEqualTo(200);

    MockHttpServletRequest overLimit =
        new MockHttpServletRequest("POST", "/intentManagement/v5/intentSpecification");
    overLimit.setContent(new byte[1_048_577]);
    MockHttpServletResponse rejected = new MockHttpServletResponse();
    FilterChain rejectedChain = mock(FilterChain.class);
    filter.doFilter(overLimit, rejected, rejectedChain);
    assertThat(rejected.getStatus()).isEqualTo(413);
    assertThat(rejected.getContentAsString())
        .contains("\"code\":\"PAYLOAD_TOO_LARGE\"")
        .contains("\"reason\":\"REQUEST_SIZE_LIMIT_EXCEEDED\"");
    verify(rejectedChain, never()).doFilter(any(), any());
  }

  @Test
  void chunkedBodyIsBoundedAtTheDefaultLimitWithoutADeclaredLength() throws Exception {
    RequestSizeLimitFilter filter =
        new RequestSizeLimitFilter(new HttpRequestLimitProperties(0), newErrorResponseWriter());

    HttpServletRequest atLimit = mock(HttpServletRequest.class);
    when(atLimit.getContentLengthLong()).thenReturn(-1L);
    when(atLimit.getInputStream())
        .thenReturn(
            new DelegatingServletInputStream(new ByteArrayInputStream(new byte[1_048_576])));
    MockHttpServletResponse okResponse = new MockHttpServletResponse();
    FilterChain okChain = mock(FilterChain.class);
    filter.doFilter(atLimit, okResponse, okChain);
    verify(okChain).doFilter(any(), any());

    HttpServletRequest overLimit = mock(HttpServletRequest.class);
    when(overLimit.getContentLengthLong()).thenReturn(-1L);
    when(overLimit.getInputStream())
        .thenReturn(
            new DelegatingServletInputStream(new ByteArrayInputStream(new byte[1_048_577])));
    MockHttpServletResponse rejected = new MockHttpServletResponse();
    FilterChain rejectedChain = mock(FilterChain.class);
    filter.doFilter(overLimit, rejected, rejectedChain);
    assertThat(rejected.getStatus()).isEqualTo(413);
    assertThat(rejected.getContentAsString())
        .contains("\"reason\":\"REQUEST_SIZE_LIMIT_EXCEEDED\"")
        .contains("\"status\":413");
    verify(rejectedChain, never()).doFilter(any(), any());
  }
}
