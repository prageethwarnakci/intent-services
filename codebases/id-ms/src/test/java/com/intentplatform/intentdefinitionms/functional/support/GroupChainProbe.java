package com.intentplatform.intentdefinitionms.functional.support;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A test-only servlet filter that sits after the whole security chain, right before the servlet
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652).
 * It is a container filter that runs last, so the group-context filter has already decided and the
 * authorisation filter has already allowed the request when it runs, and an exception it throws
 * travels back through both. It does nothing unless the request carries one of its two headers, so
 * it can stay in a context that other requests use. Import {@link Config} into a
 * {@code @SpringBootTest}.
 *
 * <ul>
 *   <li>{@value #FAILURE_HEADER}: the value names the {@link Failure} to throw.
 *   <li>{@value #CAPTURE_HEADER}: the authentication that the servlet would see is kept under the
 *       correlation identifier of the request, for {@link #capturedFor(String)}. The probe runs
 *       inside the security context scope, on the request thread, so this is what a controller
 *       reads from the security context holder.
 * </ul>
 */
public final class GroupChainProbe {

  public static final String FAILURE_HEADER = "x-test-chain-failure";
  public static final String CAPTURE_HEADER = "x-test-capture-auth";

  /** What the probe throws; the header value is the lower-case name. */
  public enum Failure {
    /** An {@code IOException}, as when the client goes away. */
    IO,
    /** A {@code ServletException} with no cause. */
    SERVLET,
    /** An {@code IllegalStateException}. */
    RUNTIME,
    /** A {@code ServletException} that has an access denial as its cause. */
    ACCESS_DENIED_CAUSE;

    /** The header value that asks for this failure. */
    public String headerValue() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  private static final Map<String, Authentication> CAPTURED = new ConcurrentHashMap<>();

  private GroupChainProbe() {}

  /** The authentication captured for the request sent under {@code correlationId}, or null. */
  public static Authentication capturedFor(String correlationId) {
    return CAPTURED.get(correlationId);
  }

  private static final class ProbeFilter extends OncePerRequestFilter implements Ordered {

    @Override
    public int getOrder() {
      // Far after the security chain, which is registered at -100.
      return Ordered.LOWEST_PRECEDENCE - 10;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
        throws ServletException, IOException {
      if (request.getHeader(CAPTURE_HEADER) != null) {
        CAPTURED.put(
            request.getHeader("X-Correlation-Id"),
            SecurityContextHolder.getContext().getAuthentication());
      }
      String failure = request.getHeader(FAILURE_HEADER);
      if (failure != null) {
        fail(Failure.valueOf(failure.toUpperCase(java.util.Locale.ROOT)));
      }
      filterChain.doFilter(request, response);
    }

    private static void fail(Failure failure) throws ServletException, IOException {
      switch (failure) {
        case IO -> throw new IOException("chain probe: an I/O failure after the check");
        case SERVLET ->
            throw new ServletException("chain probe: a servlet failure after the check");
        case RUNTIME ->
            throw new IllegalStateException("chain probe: a runtime failure after the check");
        case ACCESS_DENIED_CAUSE ->
            throw new ServletException(
                "chain probe: a wrapper", new AccessDeniedException("chain probe: a denial"));
      }
    }
  }

  /** Import this into a {@code @SpringBootTest} to put the probe after the security chain. */
  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    OncePerRequestFilter groupChainProbeFilter() {
      return new ProbeFilter();
    }
  }
}
