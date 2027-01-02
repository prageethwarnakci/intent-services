package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.authorization.GroupIdSyntax;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The group-context check (ADR-021 sections 10 and 11; ID MS specification 3.15). It sits in the
 * security chain after exception translation and before authorisation, and is not registered with
 * the servlet container. For an authenticated bearer token it reads the one {@code x-group-id},
 * resolves the caller's roles from the group's entry, with the token's {@code iss}, {@code sub} and
 * {@code aud} for the binding of a platform entry, and puts the {@link GroupDecision} on the
 * request for the audit service, with the peer identity a platform entry bound.
 *
 * <p>The group mode applies to token calls:
 *
 * <ul>
 *   <li>{@code off}: nothing is read or decided.
 *   <li>{@code observe}: the decision is computed and audited; the request goes on unchanged.
 *   <li>{@code enforce}: a refusal ends the request, and the entry's roles replace the token's
 *       authorities so the route rules and the field rule run on them.
 * </ul>
 *
 * <p>A gateway call ({@link GatewayCallAuthentication}) is checked in full in every mode, as a
 * token call is under {@code enforce}, whatever {@code unconfiguredDefault} says: its roles come
 * from its group's entry only, a group with no entry or a platform entry is refused, and its
 * decision never carries the {@code OBSERVE_} prefix (ID MS Specification section 3.15, "Modes";
 * ID-AC-143). It has no token roles, so it has no role-mismatch step. Its caller identity becomes
 * the group id in lower case once the header is read, and its peer identity on the decision is the
 * gateway identity (ID-AC-122 (a)).
 *
 * <p>Every step of the check runs inside one guard: on a gateway call and under {@code enforce} an
 * unexpected failure ends the request with the governed {@code 500}, under {@code observe} a token
 * call's failure is logged and the request goes on. The chain that runs after the check is outside
 * the guard.
 */
public class GroupContextFilter extends OncePerRequestFilter {

  static final String GROUP_HEADER = "x-group-id";

  private static final Logger log = LoggerFactory.getLogger(GroupContextFilter.class);
  private static final String ROLE_PREFIX = "ROLE_";
  private static final int MAX_CAUSE_DEPTH = 16;

  /** The steps of the check, named in the log line of an unexpected failure. */
  private enum Stage {
    HEADER,
    LOOKUP,
    ROLES,
    REPLACEMENT
  }

  /** The step the check of one request has reached. */
  private static final class Progress {
    private Stage stage = Stage.HEADER;
  }

  private final GroupPolicy policy;
  private final GroupEntryLookup entryLookup;
  private final GroupRoleResolver roleResolver;
  private final GroupAuthorityReplacer authorityReplacer;
  private final SecurityErrorResponseWriter responseWriter;
  private final IdMsAuditService auditService;

  public GroupContextFilter(
      GroupPolicy policy,
      GroupEntryLookup entryLookup,
      GroupRoleResolver roleResolver,
      GroupAuthorityReplacer authorityReplacer,
      SecurityErrorResponseWriter responseWriter,
      IdMsAuditService auditService) {
    this.policy = policy;
    this.entryLookup = entryLookup;
    this.roleResolver = roleResolver;
    this.authorityReplacer = authorityReplacer;
    this.responseWriter = responseWriter;
    this.auditService = auditService;
  }

  /** The outcome of reading the group header: one well-formed value, or the reason it is not. */
  private record Header(String received, GroupReason failure) {}

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    if (PermittedRoutes.MATCHER.matches(request)) {
      return true;
    }
    // The mode applies to token calls; a gateway call is checked in every mode.
    return policy.mode() == GroupPolicy.Mode.OFF && !GatewayCallAuthentication.isCurrent();
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    GatewayCallAuthentication gatewayCall =
        authentication instanceof GatewayCallAuthentication gateway && gateway.isAuthenticated()
            ? gateway
            : null;
    JwtAuthenticationToken token =
        authentication instanceof JwtAuthenticationToken jwt && jwt.isAuthenticated() ? jwt : null;
    if (gatewayCall == null && (token == null || policy.mode() == GroupPolicy.Mode.OFF)) {
      filterChain.doFilter(request, response);
      return;
    }

    boolean enforce = gatewayCall != null || policy.mode() == GroupPolicy.Mode.ENFORCE;
    Progress progress = new Progress();
    GroupDecision decision;
    try {
      decision =
          gatewayCall != null
              ? decideGatewayCall(request, gatewayCall, progress)
              : decide(request, token, enforce, progress);
    } catch (RuntimeException failure) {
      // Only the step and the class are logged: the message of a failure here may hold
      // caller-supplied text. The correlation id was validated by the correlation filter.
      String stage = progress.stage.name().toLowerCase(Locale.ROOT);
      String errorType = failure.getClass().getSimpleName();
      if (enforce) {
        log.error(
            "Group check failed, the request is refused: stage={} errorType={} correlationId={}",
            stage,
            errorType,
            correlationId());
        // The check failed, so the request has no group decision; the record carries the server
        // error's own reason (specification section 3.18, "A server error").
        auditService.recordServerError(request);
        responseWriter.write(
            response,
            HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
            "INTERNAL_ERROR",
            "UNEXPECTED_ERROR",
            "An unexpected server error occurred while processing the request.");
        return;
      }
      log.warn(
          "Group check failed, the request goes on as before: stage={} errorType={} correlationId={}",
          stage,
          errorType,
          correlationId());
      filterChain.doFilter(request, response);
      return;
    }

    request.setAttribute(GroupDecision.REQUEST_ATTRIBUTE, decision);
    if (enforce && decision.reason() != null) {
      refuse(request, response, decision.reason());
      return;
    }

    try {
      filterChain.doFilter(request, response);
    } catch (IOException | ServletException | RuntimeException failure) {
      // A denial or an authentication failure is answered, audited and completed by the exception
      // translation that runs around this filter. Anything else reaches the container without a
      // response of this service's own, so the decision is completed here as a 500.
      if (!isHandledBySecurity(failure)) {
        completeDecision(request, HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
      }
      throw failure;
    }
    completeDecision(request, response.getStatus());
  }

  /**
   * The decision for the request. Under {@code enforce} an allowed request also gets the entry's
   * roles as its authorities; nothing is changed for a refused one or under {@code observe}.
   */
  private GroupDecision decide(
      HttpServletRequest request,
      JwtAuthenticationToken token,
      boolean enforce,
      Progress progress) {
    Set<String> tokenRoles = tokenRolesOf(token);
    String prefix = enforce ? "" : "OBSERVE_";
    String policyVersion = policy.policyVersion();

    Header header = readHeader(request);
    if (header.failure() != null) {
      return refused(null, null, null, null, tokenRoles, prefix, policyVersion, header.failure());
    }
    String received = header.received();

    progress.stage = Stage.LOOKUP;
    Optional<GroupPolicy.Entry> entry = entryLookup.find(received);
    progress.stage = Stage.ROLES;
    GroupRoleResolution resolution =
        roleResolver.resolve(entry, callerOf(token, tokenRoles), policy.unconfiguredDefault());
    if (resolution.denial() != null) {
      return refused(
          received,
          resolution.derivedRoles(),
          resolution.grantSource(),
          resolution.peerIdentity(),
          tokenRoles,
          prefix,
          policyVersion,
          resolution.denial());
    }

    // Under coarse-only the token's own authorities stand as they are, so nothing is rebuilt.
    if (enforce && !EntryGroupRoleResolver.COARSE_ONLY.equals(resolution.grantSource())) {
      progress.stage = Stage.REPLACEMENT;
      authenticate(authorityReplacer.replace(token, resolution.derivedRoles()));
    }
    return new GroupDecision(
        received,
        resolution.derivedRoles(),
        tokenRoles,
        resolution.peerIdentity(),
        prefix + "ALLOW",
        resolution.grantSource(),
        policyVersion,
        null);
  }

  /**
   * The decision for a gateway call: the steps of {@code enforce}, with the entry's roles as the
   * only roles and no token role step. An allowed call gets the entry's roles as its authorities.
   */
  private GroupDecision decideGatewayCall(
      HttpServletRequest request, GatewayCallAuthentication gatewayCall, Progress progress) {
    String policyVersion = policy.policyVersion();
    String peerIdentity = gatewayCall.gatewayIdentity();

    Header header = readHeader(request);
    if (header.failure() != null) {
      return refused(null, null, null, peerIdentity, null, "", policyVersion, header.failure());
    }
    String received = header.received();
    GatewayCallAuthentication caller =
        gatewayCall.withCallerIdentity(GroupIdSyntax.lowerCaseAscii(received));
    authenticate(caller);

    progress.stage = Stage.LOOKUP;
    Optional<GroupPolicy.Entry> entry = entryLookup.find(received);
    progress.stage = Stage.ROLES;
    GroupRoleResolution resolution = roleResolver.resolveGatewayCall(entry);
    if (resolution.denial() != null) {
      return refused(
          received,
          resolution.derivedRoles(),
          resolution.grantSource(),
          peerIdentity,
          null,
          "",
          policyVersion,
          resolution.denial());
    }

    progress.stage = Stage.REPLACEMENT;
    authenticate(caller.withRoles(resolution.derivedRoles()));
    return new GroupDecision(
        received,
        resolution.derivedRoles(),
        null,
        peerIdentity,
        "ALLOW",
        resolution.grantSource(),
        policyVersion,
        null);
  }

  /**
   * Reads the one group header. The request firewall refuses a value holding a character outside
   * its allowed set, which is how a non-ASCII byte arrives: the header is malformed. The
   * rejection's message holds the value, so neither is logged or kept.
   */
  private static Header readHeader(HttpServletRequest request) {
    List<String> lines;
    try {
      lines = headerLines(request);
    } catch (RequestRejectedException rejected) {
      return new Header(null, GroupReason.GROUP_HEADER_MALFORMED);
    }
    if (lines.isEmpty()) {
      return new Header(null, GroupReason.GROUP_CONTEXT_REQUIRED);
    }
    String received = lines.get(0);
    if (lines.size() > 1 || !GroupIdSyntax.isValid(received)) {
      return new Header(null, GroupReason.GROUP_HEADER_MALFORMED);
    }
    return new Header(received, null);
  }

  private static void authenticate(Authentication authentication) {
    SecurityContext context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(authentication);
    SecurityContextHolder.setContext(context);
  }

  private static GroupDecision refused(
      String groupId,
      Set<String> derivedRoles,
      String grantSource,
      String peerIdentity,
      Set<String> tokenRoles,
      String prefix,
      String policyVersion,
      GroupReason reason) {
    return new GroupDecision(
        groupId,
        derivedRoles,
        tokenRoles,
        peerIdentity,
        prefix + "DENY",
        grantSource,
        policyVersion,
        reason);
  }

  /** Every line of the header, so a repeated header is seen as such and not split on commas. */
  private static List<String> headerLines(HttpServletRequest request) {
    var values = request.getHeaders(GROUP_HEADER);
    return values == null ? List.of() : Collections.list(values);
  }

  private static Set<String> tokenRolesOf(JwtAuthenticationToken token) {
    return token.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .filter(authority -> authority != null && authority.startsWith(ROLE_PREFIX))
        .map(authority -> authority.substring(ROLE_PREFIX.length()).toLowerCase(Locale.ROOT))
        .collect(Collectors.toUnmodifiableSet());
  }

  /** The claims of the verified token that the role resolver reads. */
  private static GroupRoleResolver.Caller callerOf(
      JwtAuthenticationToken token, Set<String> tokenRoles) {
    Jwt jwt = token.getToken();
    return new GroupRoleResolver.Caller(
        jwt.getClaimAsString(JwtClaimNames.ISS),
        jwt.getClaimAsString(JwtClaimNames.SUB),
        jwt.getAudience(),
        tokenRoles);
  }

  /** Ends the request of a refusal under {@code enforce}, with the audit record written first. */
  private void refuse(HttpServletRequest request, HttpServletResponse response, GroupReason reason)
      throws IOException {
    if (reason != GroupReason.GROUP_HEADER_MALFORMED) {
      // The access-denied handling answers, audits and logs it.
      throw new GroupAccessDeniedException(reason);
    }
    auditService.recordFailure(request, reason.name());
    auditService.completeDecision(request, HttpServletResponse.SC_BAD_REQUEST);
    responseWriter.write(
        response,
        HttpServletResponse.SC_BAD_REQUEST,
        "BAD_REQUEST",
        reason.name(),
        "The x-group-id header must carry exactly one valid group id.");
  }

  private void completeDecision(HttpServletRequest request, int status) {
    try {
      auditService.completeDecision(request, status);
    } catch (RuntimeException failure) {
      log.warn(
          "Group decision could not be completed: errorType={} correlationId={}",
          failure.getClass().getSimpleName(),
          correlationId());
    }
  }

  /**
   * Whether the exception translation of the security chain answers {@code failure}: it looks for
   * an authentication failure or an access denial among the causes, as this does (bounded, so a
   * cause cycle cannot loop).
   */
  private static boolean isHandledBySecurity(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (current instanceof AccessDeniedException || current instanceof AuthenticationException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static String correlationId() {
    String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
    return correlationId == null ? "unknown" : correlationId;
  }
}
