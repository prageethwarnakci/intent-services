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
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The group-context check (ADR-021 sections 10 and 11; ID MS specification 3.15). It sits in the
 * security chain after exception translation and before authorisation, and is not registered with
 * the servlet container. For an authenticated bearer token it reads the one {@code x-group-id},
 * resolves the caller's roles from the group's entry and puts the {@link GroupDecision} on the
 * request for the audit service. A platform entry is honoured only for a service token bound to it,
 * which is checked before any role is resolved.
 *
 * <ul>
 *   <li>{@code off}: nothing is read or decided.
 *   <li>{@code observe}: the decision is computed and audited; the request goes on unchanged.
 *   <li>{@code enforce}: a refusal ends the request, and the resolved roles replace the token's
 *       authorities so the route rules and the field rule run on them.
 * </ul>
 *
 * Every step of the check runs inside one guard: under {@code enforce} an unexpected failure ends
 * the request with the governed {@code 500}, under {@code observe} it is logged and the request
 * goes on. The chain that runs after the check is outside the guard.
 */
public class GroupContextFilter extends OncePerRequestFilter {

  static final String GROUP_HEADER = "x-group-id";
  static final String PLATFORM = "platform";

  private static final Logger log = LoggerFactory.getLogger(GroupContextFilter.class);
  private static final String ROLE_PREFIX = "ROLE_";
  private static final int MAX_CAUSE_DEPTH = 16;

  /** The steps of the check, named in the log line of an unexpected failure. */
  private enum Stage {
    HEADER,
    LOOKUP,
    TOKEN_BINDING,
    ROLES,
    REPLACEMENT
  }

  /** The step the check of one request has reached. */
  private static final class Progress {
    private Stage stage = Stage.HEADER;
  }

  private final GroupPolicy policy;
  private final GroupEntryLookup entryLookup;
  private final ServiceTokenBinding tokenBinding;
  private final GroupRoleResolver roleResolver;
  private final GroupAuthorityReplacer authorityReplacer;
  private final SecurityErrorResponseWriter responseWriter;
  private final IdMsAuditService auditService;

  /**
   * A filter that checks platform entries with the standard rule, {@link ListedNameTokenBinding}.
   */
  public GroupContextFilter(
      GroupPolicy policy,
      GroupEntryLookup entryLookup,
      GroupRoleResolver roleResolver,
      GroupAuthorityReplacer authorityReplacer,
      SecurityErrorResponseWriter responseWriter,
      IdMsAuditService auditService) {
    this(
        policy,
        entryLookup,
        new ListedNameTokenBinding(),
        roleResolver,
        authorityReplacer,
        responseWriter,
        auditService);
  }

  public GroupContextFilter(
      GroupPolicy policy,
      GroupEntryLookup entryLookup,
      ServiceTokenBinding tokenBinding,
      GroupRoleResolver roleResolver,
      GroupAuthorityReplacer authorityReplacer,
      SecurityErrorResponseWriter responseWriter,
      IdMsAuditService auditService) {
    this.policy = policy;
    this.entryLookup = entryLookup;
    this.tokenBinding = tokenBinding;
    this.roleResolver = roleResolver;
    this.authorityReplacer = authorityReplacer;
    this.responseWriter = responseWriter;
    this.auditService = auditService;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return policy.mode() == GroupPolicy.Mode.OFF || PermittedRoutes.MATCHER.matches(request);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (!(authentication instanceof JwtAuthenticationToken token) || !token.isAuthenticated()) {
      filterChain.doFilter(request, response);
      return;
    }

    boolean enforce = policy.mode() == GroupPolicy.Mode.ENFORCE;
    Progress progress = new Progress();
    GroupDecision decision;
    try {
      decision = decide(request, token, enforce, progress);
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
   * The decision for the request. Under {@code enforce} an allowed request also gets the resolved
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

    List<String> lines;
    try {
      lines = headerLines(request);
    } catch (RequestRejectedException rejected) {
      // The request firewall refuses a value holding a character outside its allowed set, which is
      // how a non-ASCII byte arrives: the header is malformed. The rejection's message holds the
      // value, so neither is logged or kept.
      return refused(
          null, null, null, tokenRoles, prefix, policyVersion, GroupReason.GROUP_HEADER_MALFORMED);
    }
    if (lines.isEmpty()) {
      return refused(
          null, null, null, tokenRoles, prefix, policyVersion, GroupReason.GROUP_CONTEXT_REQUIRED);
    }
    String received = lines.get(0);
    if (lines.size() > 1 || !GroupIdSyntax.isValid(received)) {
      return refused(
          null, null, null, tokenRoles, prefix, policyVersion, GroupReason.GROUP_HEADER_MALFORMED);
    }

    progress.stage = Stage.LOOKUP;
    Optional<GroupPolicy.Entry> entry = entryLookup.find(received);
    boolean platform = entry.isPresent() && entry.get().platform();
    String peerIdentity = null;
    if (platform) {
      progress.stage = Stage.TOKEN_BINDING;
      Optional<String> boundName = tokenBinding.boundName(entry.get(), token.getToken());
      if (boundName.isEmpty()) {
        return refused(
            received,
            null,
            null,
            tokenRoles,
            prefix,
            policyVersion,
            GroupReason.GROUP_NOT_AUTHORIZED);
      }
      peerIdentity = boundName.get();
    }
    progress.stage = Stage.ROLES;
    GroupRoleResolution resolution =
        platform
            ? boundPlatformRoles(entry.get(), tokenRoles)
            : roleResolver.resolve(entry, tokenRoles, policy.unconfiguredDefault());
    if (resolution.denial() != null) {
      return refused(
          received,
          resolution.derivedRoles(),
          resolution.grantSource(),
          peerIdentity,
          tokenRoles,
          prefix,
          policyVersion,
          resolution.denial());
    }

    // Under coarse-only the token's own authorities stand as they are, so nothing is rebuilt.
    if (enforce && !EntryGroupRoleResolver.COARSE_ONLY.equals(resolution.grantSource())) {
      progress.stage = Stage.REPLACEMENT;
      JwtAuthenticationToken replaced = authorityReplacer.replace(token, resolution.derivedRoles());
      SecurityContext context = SecurityContextHolder.createEmptyContext();
      context.setAuthentication(replaced);
      SecurityContextHolder.setContext(context);
    }
    return new GroupDecision(
        received,
        resolution.derivedRoles(),
        tokenRoles,
        peerIdentity,
        prefix + "ALLOW",
        resolution.grantSource(),
        policyVersion,
        null);
  }

  /**
   * The roles of a service token bound to the platform entry: the roles the token claims, all of
   * which the entry must hold (ADR-021 sections 11.1 step 5 and 13.4). The entry is a ceiling and
   * adds no role the token does not claim. A refusal carries the entry's roles, so its record shows
   * what the claim was checked against.
   */
  private static GroupRoleResolution boundPlatformRoles(
      GroupPolicy.Entry entry, Set<String> tokenRoles) {
    Set<String> entryRoles = EntryGroupRoleResolver.roleNamesOf(entry);
    return entryRoles.containsAll(tokenRoles)
        ? new GroupRoleResolution(tokenRoles, PLATFORM, null)
        : new GroupRoleResolution(entryRoles, PLATFORM, GroupReason.GROUP_ROLE_MISMATCH);
  }

  /** A refusal that no service token binding was established for. */
  private static GroupDecision refused(
      String groupId,
      Set<String> derivedRoles,
      String grantSource,
      Set<String> tokenRoles,
      String prefix,
      String policyVersion,
      GroupReason reason) {
    return refused(
        groupId, derivedRoles, grantSource, null, tokenRoles, prefix, policyVersion, reason);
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
