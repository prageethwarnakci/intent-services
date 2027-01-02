package com.intentplatform.intentcontrollerms.web;

import com.intentplatform.intentcontrollerms.config.HttpRequestLimitProperties;
import com.intentplatform.intentcontrollerms.security.SecurityErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestSizeLimitFilter extends OncePerRequestFilter {

  private static final int READ_CHUNK_SIZE = 8192;

  private final HttpRequestLimitProperties properties;
  private final SecurityErrorResponseWriter errorResponseWriter;

  public RequestSizeLimitFilter(
      HttpRequestLimitProperties properties, SecurityErrorResponseWriter errorResponseWriter) {
    this.properties = properties;
    this.errorResponseWriter = errorResponseWriter;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    long maxBytes = properties.maxRequestBytes();
    long declaredLength = request.getContentLengthLong();
    if (declaredLength > maxBytes) {
      rejectAsTooLarge(response);
      return;
    }

    byte[] body;
    try {
      body = readBounded(request.getInputStream(), maxBytes);
    } catch (RequestBodyTooLargeException exception) {
      rejectAsTooLarge(response);
      return;
    }

    filterChain.doFilter(new CachedBodyHttpServletRequest(request, body), response);
  }

  /**
   * Reads the entire body while counting actual bytes, independent of the declared Content-Length
   * header. This is the only reliable guard against a chunked-transfer-encoding request (or one
   * with a false/omitted Content-Length), since {@code getContentLengthLong()} returns -1 in that
   * case and would otherwise let an unbounded body through.
   */
  private byte[] readBounded(InputStream input, long maxBytes) throws IOException {
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    byte[] chunk = new byte[READ_CHUNK_SIZE];
    long total = 0;
    int read;
    while ((read = input.read(chunk)) != -1) {
      total += read;
      if (total > maxBytes) {
        throw new RequestBodyTooLargeException();
      }
      captured.write(chunk, 0, read);
    }
    return captured.toByteArray();
  }

  private void rejectAsTooLarge(HttpServletResponse response) throws IOException {
    errorResponseWriter.write(
        response,
        HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
        "PAYLOAD_TOO_LARGE",
        "REQUEST_SIZE_LIMIT_EXCEEDED",
        "The request body exceeds the configured maximum size.");
  }

  private static final class RequestBodyTooLargeException extends RuntimeException {}

  private static final class CachedBodyHttpServletRequest extends HttpServletRequestWrapper {

    private final byte[] body;

    CachedBodyHttpServletRequest(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public ServletInputStream getInputStream() {
      return new CachedBodyServletInputStream(body);
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(
          new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8));
    }
  }

  private static final class CachedBodyServletInputStream extends ServletInputStream {

    private final ByteArrayInputStream buffer;

    CachedBodyServletInputStream(byte[] body) {
      this.buffer = new ByteArrayInputStream(body);
    }

    @Override
    public boolean isFinished() {
      return buffer.available() == 0;
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setReadListener(ReadListener readListener) {
      throw new UnsupportedOperationException("Async read listeners are not supported");
    }

    @Override
    public int read() {
      return buffer.read();
    }

    @Override
    public int read(byte[] b, int off, int len) {
      return buffer.read(b, off, len);
    }
  }
}
