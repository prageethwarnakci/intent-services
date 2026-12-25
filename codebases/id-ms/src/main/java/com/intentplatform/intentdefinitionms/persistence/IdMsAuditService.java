package com.intentplatform.intentdefinitionms.persistence;

import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.logging.LogValues;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Writes the audit records of ID MS. A request that the group check decided carries a {@link
 * GroupDecision}: every record written for it gains the group columns instead of a second row, a
 * request that would write no record gets one decision record from {@link #completeDecision}, and
 * the decision is always written to the structured log line, whether or not the row is stored
 * (ADR-021 section 14.1).
 */
@Service
public class IdMsAuditService {

  private static final Logger log = LoggerFactory.getLogger(IdMsAuditService.class);

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String RECORDED_ATTRIBUTE = IdMsAuditService.class.getName() + ".recorded";
  private static final String OPERATION_REASON_ATTRIBUTE =
      IdMsAuditService.class.getName() + ".operationReason";
  private static final String LOGGED_ATTRIBUTE = IdMsAuditService.class.getName() + ".logged";
  // The length of the spec_key column.
  private static final int SPEC_KEY_COLUMN_LENGTH = 256;

  private final IdMsAuditRepository repository;
  private final AuditMetrics auditMetrics;

  public IdMsAuditService(IdMsAuditRepository repository, AuditMetrics auditMetrics) {
    this.repository = repository;
    this.auditMetrics = auditMetrics;
  }

  public void recordSpecificationSuccess(
      String operation,
      IntentSpecificationRecord record,
      String previousLifecycleStatus,
      String newLifecycleStatus,
      String reasonCode) {
    HttpServletRequest request = currentRequest();
    persist(
        request,
        newRecord(
            request,
            operation,
            record.getSpecId(),
            record.getSpecKey(),
            record.getVersion(),
            previousLifecycleStatus,
            newLifecycleStatus,
            "SUCCESS",
            reasonCode),
        reasonCode);
  }

  public void recordSubscriptionSuccess(
      String operation, String subscriptionId, String reasonCode) {
    HttpServletRequest request = currentRequest();
    persist(
        request,
        newRecord(
            request, operation, subscriptionId, null, null, null, null, "SUCCESS", reasonCode),
        reasonCode);
  }

  public void recordFailure(String operation, String resourceId, String reasonCode) {
    recordFailure(currentRequest(), operation, resourceId, reasonCode);
  }

  public void recordFailure(HttpServletRequest request, String reasonCode) {
    recordFailure(request, resolveOperation(request), resolveResourceId(request), reasonCode);
  }

  private void recordFailure(
      HttpServletRequest request, String operation, String resourceId, String reasonCode) {
    persist(
        request,
        newRecord(request, operation, resourceId, null, null, null, null, "FAILURE", reasonCode),
        reasonCode);
  }

  /**
   * Closes the decision of a request that the group check decided: writes the decision record if no
   * record was written for the request, and writes the decision log line, once. Does nothing for a
   * request without a group decision, or when the decision was already completed.
   *
   * @param status the HTTP status the request is answered with
   */
  public void completeDecision(HttpServletRequest request, int status) {
    GroupDecision decision = decisionOf(request);
    if (decision == null || request.getAttribute(LOGGED_ATTRIBUTE) != null) {
      return;
    }
    request.setAttribute(LOGGED_ATTRIBUTE, Boolean.TRUE);
    if (request.getAttribute(RECORDED_ATTRIBUTE) == null) {
      String operationReason = decision.reason() == null ? null : decision.reason().name();
      persist(
          request,
          newRecord(
              request,
              resolveOperation(request),
              resolveResourceId(request),
              null,
              null,
              null,
              null,
              status < 400 ? "SUCCESS" : "FAILURE",
              operationReason),
          null);
    }
    logDecision(request, decision, status);
  }

  private IdMsAuditRecord newRecord(
      HttpServletRequest request,
      String operation,
      String resourceId,
      String specKey,
      String version,
      String previousLifecycleStatus,
      String newLifecycleStatus,
      String result,
      String operationReason) {
    GroupDecision decision = decisionOf(request);
    // One reason column: the group reason when the request has one, else the operation's own.
    String reasonColumn =
        decision != null && decision.reason() != null ? decision.reason().name() : operationReason;
    // A record of an operation names its own row's key; a decision record or a failure names the
    // key the binding evaluated, if it evaluated one.
    String keyColumn =
        specKey != null
            ? specKey
            : decision == null
                ? null
                : LogValues.storable(decision.specKey(), SPEC_KEY_COLUMN_LENGTH);
    IdMsAuditRecord record =
        new IdMsAuditRecord(
            LogValues.storable(operation),
            LogValues.storable(resourceId),
            keyColumn,
            version,
            previousLifecycleStatus,
            newLifecycleStatus,
            currentCorrelationId(),
            currentCallerIdentity(),
            result,
            reasonColumn);
    if (decision != null) {
      record.recordGroupDecision(
          decision.groupId(),
          decision.derivedRoles(),
          decision.tokenRoles(),
          decision.peerIdentity(),
          decision.decision(),
          decision.grantSource(),
          decision.policyVersion());
    }
    return record;
  }

  private void persist(HttpServletRequest request, IdMsAuditRecord record, String operationReason) {
    if (request != null) {
      request.setAttribute(RECORDED_ATTRIBUTE, Boolean.TRUE);
      // The first reason stands, except that a failure replaces an earlier success: a success row
      // can be rolled back with its transaction and the request then fail.
      if (operationReason != null
          && (request.getAttribute(OPERATION_REASON_ATTRIBUTE) == null
              || "FAILURE".equals(record.getResult()))) {
        request.setAttribute(OPERATION_REASON_ATTRIBUTE, operationReason);
      }
    }
    try {
      repository.save(record);
      log.info(
          "audit operation={} resourceId={} correlationId={} result={} reasonCode={}",
          loggable(record.getOperation()),
          loggable(record.getResourceId()),
          record.getCorrelationId(),
          record.getResult(),
          record.getReasonCode());
    } catch (RuntimeException exception) {
      auditMetrics.recordWriteFailure();
      log.warn(
          "audit persistence failed operation={} resourceId={} correlationId={} result={} reasonCode={} errorType={}",
          loggable(record.getOperation()),
          loggable(record.getResourceId()),
          record.getCorrelationId(),
          record.getResult(),
          record.getReasonCode(),
          exception.getClass().getSimpleName());
    }
  }

  /**
   * One line of space-separated {@code key=value} pairs. Every value is a fixed word, a hash, the
   * correlation identifier the correlation filter validated, a method token, a route template or a
   * group id that matched the group id syntax, so no caller-supplied text reaches the line.
   */
  private void logDecision(HttpServletRequest request, GroupDecision decision, int status) {
    Object recordedOperationReason = request.getAttribute(OPERATION_REASON_ATTRIBUTE);
    String operationReason = recordedOperationReason instanceof String reason ? reason : null;
    String reasonCode = decision.reason() != null ? decision.reason().name() : operationReason;
    StringBuilder line = new StringBuilder("group decision");
    line.append(" groupId=").append(decision.groupId() == null ? "-" : decision.groupId());
    line.append(" decision=").append(decision.decision());
    if (reasonCode != null) {
      line.append(" reasonCode=").append(reasonCode);
    }
    line.append(" policyVersion=").append(decision.policyVersion());
    line.append(" correlationId=").append(currentCorrelationId());
    line.append(" httpMethod=").append(loggable(request.getMethod()));
    line.append(" route=").append(routeOf(request));
    if (decision.specKey() != null) {
      // The key of a create comes from the body: it is cleaned like the route, and never empty.
      String key = loggable(decision.specKey());
      line.append(" specKey=").append(key.isEmpty() ? "-" : key);
    }
    if (decision.visibleCount() != null) {
      line.append(" visibleCount=").append(decision.visibleCount());
    }
    line.append(" status=").append(status);
    if (decision.reason() != null && operationReason != null) {
      line.append(" operationReason=").append(operationReason);
    }
    log.info("{}", line);
  }

  /**
   * A value for a {@code key=value} log line: bounded as {@link LogValues#storable(String)}, with a
   * space and an {@code =} also replaced, so a caller-chosen path cannot split the line or forge a
   * field.
   */
  private static String loggable(String value) {
    String bounded = LogValues.storable(value);
    return bounded == null ? null : bounded.replace(' ', '_').replace('=', '_');
  }

  private GroupDecision decisionOf(HttpServletRequest request) {
    if (request != null
        && request.getAttribute(GroupDecision.REQUEST_ATTRIBUTE)
            instanceof GroupDecision decision) {
      return decision;
    }
    return null;
  }

  private HttpServletRequest currentRequest() {
    RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
    return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
  }

  private String currentCorrelationId() {
    return Optional.ofNullable(MDC.get(CorrelationIdFilter.MDC_KEY))
        .filter(StringUtils::hasText)
        .orElse("unknown");
  }

  private String currentCallerIdentity() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !authentication.isAuthenticated()) {
      return null;
    }
    String name = authentication.getName();
    return StringUtils.hasText(name) ? name : null;
  }

  private String resolveOperation(HttpServletRequest request) {
    if (request == null) {
      return "UNKNOWN_OPERATION";
    }
    String path = request.getRequestURI();
    String method = request.getMethod();
    if ("POST".equals(method) && "/intentManagement/v5/intentSpecification".equals(path)) {
      return "CREATE_SPECIFICATION";
    }
    if ("PUT".equals(method) && path.contains("/draft/")) {
      return "REPLACE_DRAFT_SPECIFICATION";
    }
    if ("PATCH".equals(method) && path.contains("/draft/")) {
      return "PATCH_DRAFT_SPECIFICATION";
    }
    if ("DELETE".equals(method) && path.contains("/hub/")) {
      return "DELETE_HUB_SUBSCRIPTION";
    }
    if ("POST".equals(method) && path.endsWith("/hub")) {
      return "CREATE_HUB_SUBSCRIPTION";
    }
    if ("DELETE".equals(method) && path.contains("/draft/")) {
      return "DELETE_DRAFT_SPECIFICATION";
    }
    if ("DELETE".equals(method)) {
      return "RETIRE_ACTIVE_SPECIFICATION";
    }
    return method + " " + path;
  }

  private String resolveResourceId(HttpServletRequest request) {
    if (request == null) {
      return null;
    }
    String path = request.getRequestURI();
    int lastSlash = path.lastIndexOf('/');
    if (lastSlash < 0 || lastSlash == path.length() - 1) {
      return null;
    }
    return path.substring(lastSlash + 1);
  }

  /** The route template of the request, so no identifier or caller-chosen path is logged. */
  private String routeOf(HttpServletRequest request) {
    String path = request.getRequestURI();
    if (path.equals(SPEC_BASE) || path.equals(SPEC_BASE + "/hub")) {
      return path;
    }
    if (path.startsWith(SPEC_BASE + "/")) {
      String rest = path.substring(SPEC_BASE.length() + 1);
      if (rest.startsWith("hub/") && rest.indexOf('/', 4) < 0) {
        return SPEC_BASE + "/hub/{id}";
      }
      if (rest.startsWith("draft/") && rest.indexOf('/', 6) < 0) {
        return SPEC_BASE + "/draft/{draftId}";
      }
      if (rest.indexOf('/') < 0) {
        return SPEC_BASE + "/{specId}";
      }
    }
    return "unmatched";
  }
}
