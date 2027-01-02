package com.intentplatform.intentdefinitionms.persistence;

import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.logging.LogValues;
import com.intentplatform.intentdefinitionms.security.GatewayCallAuthentication;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import com.intentplatform.intentdefinitionms.web.RouteTemplates;
import jakarta.servlet.http.HttpServletRequest;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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
 *
 * <p>A record written inside a transaction, the success record of a state change, is inserted under
 * its own savepoint on the transaction's connection ({@link IdMsAuditInsert}): when only that
 * insert fails, the change commits without it, and the loss is counted and logged once the commit
 * has happened. A record lost with its rolled-back change is not a failed write. A record written
 * outside a transaction, a decision or failure record, is saved on its own. Every failed write is
 * counted in {@code id_ms_audit_write_failure_count} and logged once at {@code ERROR} with {@code
 * severity} {@code CRITICAL} and its {@code record} kind (ID MS specification section 3.18).
 */
@Service
public class IdMsAuditService {

  private static final Logger log = LoggerFactory.getLogger(IdMsAuditService.class);

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String RECORDED_ATTRIBUTE = IdMsAuditService.class.getName() + ".recorded";
  private static final String OPERATION_REASON_ATTRIBUTE =
      IdMsAuditService.class.getName() + ".operationReason";
  private static final String LOGGED_ATTRIBUTE = IdMsAuditService.class.getName() + ".logged";
  // Set once a transaction of the request has committed with a success record it inserted.
  private static final String COMMITTED_ATTRIBUTE = IdMsAuditService.class.getName() + ".committed";
  // The length of the spec_key column.
  private static final int SPEC_KEY_COLUMN_LENGTH = 256;
  // The record kinds of the log line of a failed write.
  private static final String SUCCESS_RECORD = "success";
  private static final String DECISION_RECORD = "decision";
  private static final String FAILURE_RECORD = "failure";
  // The template of the operation of a request that no route matches.
  private static final String UNMATCHED = "unmatched";
  private static final int OPERATION_MAX_LENGTH = 128;
  // The operation name of each route of a state change, by method and route template; a refused or
  // failed request on one of these routes holds it too (ID MS Design Brief section 7.7).
  private static final Map<String, String> STATE_CHANGE_OPERATIONS =
      Map.of(
          "POST " + SPEC_BASE, "CREATE_SPECIFICATION",
          "PUT " + SPEC_BASE + "/draft/{draftId}", "REPLACE_DRAFT_SPECIFICATION",
          "PATCH " + SPEC_BASE + "/draft/{draftId}", "PATCH_DRAFT_SPECIFICATION",
          "DELETE " + SPEC_BASE + "/draft/{draftId}", "DELETE_DRAFT_SPECIFICATION",
          "DELETE " + SPEC_BASE + "/{id}", "RETIRE_ACTIVE_SPECIFICATION",
          "POST " + SPEC_BASE + "/hub", "CREATE_HUB_SUBSCRIPTION",
          "DELETE " + SPEC_BASE + "/hub/{id}", "DELETE_HUB_SUBSCRIPTION");

  private final IdMsAuditRepository repository;
  private final IdMsAuditInsert auditInsert;
  private final AuditMetrics auditMetrics;
  private final RouteTemplates routeTemplates;

  public IdMsAuditService(
      IdMsAuditRepository repository,
      IdMsAuditInsert auditInsert,
      AuditMetrics auditMetrics,
      RouteTemplates routeTemplates) {
    this.repository = repository;
    this.auditInsert = auditInsert;
    this.auditMetrics = auditMetrics;
    this.routeTemplates = routeTemplates;
  }

  /**
   * The success record of a state change of one row, named by its {@code draftId}: the {@code
   * draftId} of the draft route, or the one a create assigned (ID-AC-122 (f)).
   */
  public void recordSpecificationSuccess(
      String operation,
      IntentSpecificationRecord record,
      String previousLifecycleStatus,
      String newLifecycleStatus,
      String reasonCode) {
    recordSpecificationSuccess(
        operation,
        record,
        record.getDraftId(),
        previousLifecycleStatus,
        newLifecycleStatus,
        reasonCode);
  }

  /**
   * The success record of a retirement by its {@code id}: {@code resourceId} holds the {@code id}
   * the route names (ID-AC-122 (f)).
   */
  public void recordRetirementSuccess(
      IntentSpecificationRecord record,
      String previousLifecycleStatus,
      String newLifecycleStatus,
      String reasonCode) {
    recordSpecificationSuccess(
        "RETIRE_ACTIVE_SPECIFICATION",
        record,
        record.getSpecId(),
        previousLifecycleStatus,
        newLifecycleStatus,
        reasonCode);
  }

  /**
   * The success record of a state change of one row. Its {@code version} is the official version of
   * the record the change leaves, or, for a draft delete (no new status), the version the deleted
   * DRAFT had; a change that leaves a DRAFT, a create or an edit, holds none (ID MS Design Brief
   * section 7.7, {@code version}; ID-AC-122 (j)).
   */
  private void recordSpecificationSuccess(
      String operation,
      IntentSpecificationRecord record,
      String resourceId,
      String previousLifecycleStatus,
      String newLifecycleStatus,
      String reasonCode) {
    HttpServletRequest request = currentRequest();
    String version =
        SpecificationLifecycleStatus.DRAFT.name().equals(newLifecycleStatus)
            ? null
            : record.getVersion();
    persist(
        request,
        newRecord(
            request,
            operation,
            resourceId,
            record.getSpecKey(),
            version,
            previousLifecycleStatus,
            newLifecycleStatus,
            "SUCCESS",
            reasonCode),
        reasonCode,
        SUCCESS_RECORD);
  }

  /**
   * The success record of an effect that is applied in the transaction of a request, for a version
   * other than the one the request names. No request is judged for it, so it carries no group
   * decision fields (ID MS specification section 3.18, "Activation and retirement"); it keeps the
   * caller and the correlation identifier of the request. Its {@code resourceId} is the {@code
   * draftId} of that version, such as the version an activation retires (ID-AC-122 (f)).
   */
  public void recordSpecificationEffectSuccess(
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
            record.getDraftId(),
            record.getSpecKey(),
            record.getVersion(),
            previousLifecycleStatus,
            newLifecycleStatus,
            "SUCCESS",
            reasonCode,
            false),
        reasonCode,
        SUCCESS_RECORD);
  }

  public void recordSubscriptionSuccess(
      String operation, String subscriptionId, String reasonCode) {
    HttpServletRequest request = currentRequest();
    persist(
        request,
        newRecord(
            request, operation, subscriptionId, null, null, null, null, "SUCCESS", reasonCode),
        reasonCode,
        SUCCESS_RECORD);
  }

  public void recordFailure(String operation, String resourceId, String reasonCode) {
    recordFailure(currentRequest(), operation, resourceId, reasonCode);
  }

  public void recordFailure(HttpServletRequest request, String reasonCode) {
    Optional<RouteTemplates.MatchedRoute> route = routeTemplates.match(request);
    recordFailure(request, resolveOperation(request, route), resolveResourceId(route), reasonCode);
  }

  /**
   * The failure record of a request answered {@code 500 INTERNAL_ERROR}, reason {@code
   * UNEXPECTED_ERROR}, or the group reason when the request has one (ID MS specification section
   * 3.18, "A server error"). Nothing is written for a request with no signed-in caller, which is
   * answered {@code 401} without a record, or when a state change of the request has already
   * committed with its success record: that record stays and the request writes no second one.
   */
  public void recordServerError(HttpServletRequest request) {
    if (!isSignedIn() || (request != null && request.getAttribute(COMMITTED_ATTRIBUTE) != null)) {
      return;
    }
    recordFailure(request, "UNEXPECTED_ERROR");
  }

  private void recordFailure(
      HttpServletRequest request, String operation, String resourceId, String reasonCode) {
    persist(
        request,
        newRecord(request, operation, resourceId, null, null, null, null, "FAILURE", reasonCode),
        reasonCode,
        FAILURE_RECORD);
  }

  /**
   * Closes the decision of a request that the group check decided: writes the decision record if no
   * record was written for the request and the status is not {@code 401}, and writes the decision
   * log line, once. Does nothing for a request without a group decision, or when the decision was
   * already completed.
   *
   * @param status the HTTP status the request is answered with
   */
  public void completeDecision(HttpServletRequest request, int status) {
    GroupDecision decision = decisionOf(request);
    if (decision == null || request.getAttribute(LOGGED_ATTRIBUTE) != null) {
      return;
    }
    request.setAttribute(LOGGED_ATTRIBUTE, Boolean.TRUE);
    // A request answered 401 writes no record (specification section 3.18, "Not recorded").
    if (request.getAttribute(RECORDED_ATTRIBUTE) == null && status != 401) {
      String operationReason = decision.reason() == null ? null : decision.reason().name();
      if (operationReason == null && status == 500) {
        operationReason = "UNEXPECTED_ERROR";
      }
      Optional<RouteTemplates.MatchedRoute> route = routeTemplates.match(request);
      persist(
          request,
          newRecord(
              request,
              resolveOperation(request, route),
              resolveResourceId(route),
              null,
              null,
              null,
              null,
              status < 400 ? "SUCCESS" : "FAILURE",
              operationReason),
          null,
          status < 400 ? DECISION_RECORD : FAILURE_RECORD);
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
    return newRecord(
        request,
        operation,
        resourceId,
        specKey,
        version,
        previousLifecycleStatus,
        newLifecycleStatus,
        result,
        operationReason,
        true);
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
      String operationReason,
      boolean withGroupDecision) {
    GroupDecision decision = withGroupDecision ? decisionOf(request) : null;
    // One reason column: the group reason when the request has one, else the operation's own.
    String reasonColumn =
        decision != null && decision.reason() != null ? decision.reason().name() : operationReason;
    // A record of an operation names its own row's key; a decision record or a failure names the
    // key the binding evaluated, if it evaluated one, cut at the column length with each control
    // character replaced (ID MS Design Brief section 7.7, specKey).
    String keyColumn =
        specKey != null
            ? specKey
            : decision == null
                ? null
                : LogValues.withoutControlCharacters(decision.specKey(), SPEC_KEY_COLUMN_LENGTH);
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
    } else if (withGroupDecision) {
      // A gateway call whose group check failed has no decision, and its record still names the
      // gateway as the peer (ID-AC-122 (a)).
      currentGatewayIdentity().ifPresent(record::recordPeerIdentity);
    }
    return record;
  }

  private void persist(
      HttpServletRequest request, IdMsAuditRecord record, String operationReason, String kind) {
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
    if (TransactionSynchronizationManager.isActualTransactionActive()
        && TransactionSynchronizationManager.isSynchronizationActive()) {
      persistInTransaction(request, record, kind);
      return;
    }
    // The identifier, timestamp and service are set before the write, so a lost record's log line
    // and the row of a write that succeeds carry the same values.
    record.prePersist();
    try {
      repository.save(record);
      logWritten(record);
    } catch (RuntimeException exception) {
      recordLost(record, kind, exception.getClass().getSimpleName());
    }
  }

  /**
   * Inserts the record under its own savepoint in the running transaction. A database failure
   * propagates from {@link IdMsAuditInsert} and fails the change. When only the insert failed, the
   * loss is counted and logged after the commit; if the transaction then rolls back, the record is
   * lost with its change and is not a failed write.
   */
  private void persistInTransaction(
      HttpServletRequest request, IdMsAuditRecord record, String kind) {
    SQLException failure = auditInsert.insertUnderSavepoint(record);
    if (failure == null) {
      logWritten(record);
      if (request != null) {
        // Once the transaction commits, the change and its record are kept: a later server error
        // of the request must not add a failure record (specification section 3.18).
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
              @Override
              public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                  request.setAttribute(COMMITTED_ATTRIBUTE, Boolean.TRUE);
                }
              }
            });
      }
      return;
    }
    String errorType = failure.getClass().getSimpleName();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status == STATUS_COMMITTED) {
              recordLost(record, kind, errorType);
            }
          }
        });
  }

  private void logWritten(IdMsAuditRecord record) {
    log.info(
        "audit operation={} resourceId={} correlationId={} result={} reasonCode={}",
        loggable(record.getOperation()),
        loggable(record.getResourceId()),
        record.getCorrelationId(),
        record.getResult(),
        record.getReasonCode());
  }

  /**
   * Counts a record whose write failed and logs it once, critical, with every field of the record
   * so it can be rebuilt from the log, and the type of the failure without its message. The
   * decision column is logged as {@code groupDecision}, so the line is not read as the request's
   * decision line.
   */
  private void recordLost(IdMsAuditRecord record, String kind, String errorType) {
    auditMetrics.recordWriteFailure();
    log.atError()
        .addKeyValue("severity", "CRITICAL")
        .addKeyValue("record", kind)
        .log(
            "audit persistence failed operation={} resourceId={} correlationId={} result={}"
                + " reasonCode={} auditId={} auditTimestamp={} service={} specKey={} version={} previousLifecycleStatus={}"
                + " newLifecycleStatus={} callerIdentity={} groupId={} derivedRoles={}"
                + " tokenRoles={} peerIdentity={} groupDecision={} grantSource={} policyVersion={}"
                + " errorType={}",
            loggable(record.getOperation()),
            loggable(record.getResourceId()),
            record.getCorrelationId(),
            record.getResult(),
            record.getReasonCode(),
            record.getAuditId(),
            record.getAuditTimestamp(),
            whole(record.getService()),
            whole(record.getSpecKey()),
            whole(record.getVersion()),
            record.getPreviousLifecycleStatus(),
            record.getNewLifecycleStatus(),
            whole(record.getCallerIdentity()),
            whole(record.getGroupId()),
            whole(record.getDerivedRoles()),
            whole(record.getTokenRoles()),
            whole(record.getPeerIdentity()),
            record.getDecision(),
            record.getGrantSource(),
            whole(record.getPolicyVersion()),
            errorType);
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

  /**
   * A value for the lost-record line: kept whole, so the record can be rebuilt from the log, with
   * the same space, {@code =} and non-printable replacement as {@link #loggable(String)}.
   */
  private static String whole(String value) {
    String printable = LogValues.printable(value);
    return printable == null ? null : printable.replace(' ', '_').replace('=', '_');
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

  /** A caller that passed authentication: a present, authenticated, non-anonymous identity. */
  private boolean isSignedIn() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
        && authentication.isAuthenticated()
        && !(authentication instanceof AnonymousAuthenticationToken);
  }

  /**
   * The gateway identity when the current request is a gateway call, else empty. The caller
   * identity of a gateway call is its authentication's name: the group id in lower case, or none
   * while the group header has not been read as one well-formed value.
   */
  private Optional<String> currentGatewayIdentity() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication instanceof GatewayCallAuthentication gatewayCall
            && gatewayCall.isAuthenticated()
        ? Optional.ofNullable(gatewayCall.gatewayIdentity())
        : Optional.empty();
  }

  private String currentCallerIdentity() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication == null || !authentication.isAuthenticated()) {
      return null;
    }
    String name = authentication.getName();
    return StringUtils.hasText(name) ? name : null;
  }

  /**
   * The operation of a decision or failure record: the operation name of its route for a route of a
   * state change, else the method, a space and the route template, or {@code unmatched} in place of
   * the template when no route matches (ID MS Design Brief section 7.7). The text of the path never
   * reaches the column.
   */
  private static String resolveOperation(
      HttpServletRequest request, Optional<RouteTemplates.MatchedRoute> route) {
    if (request == null) {
      return "UNKNOWN_OPERATION";
    }
    String method = request.getMethod();
    if (route.isEmpty()) {
      return withinColumn(method, UNMATCHED);
    }
    String template = route.get().template();
    String named = STATE_CHANGE_OPERATIONS.get(method + " " + template);
    return named != null ? named : withinColumn(method, template);
  }

  /**
   * The method, a space and the ending, with the method cut so the ending always survives the
   * 128-character column; the method is the one part a caller chooses.
   */
  private static String withinColumn(String method, String ending) {
    int room = Math.max(0, OPERATION_MAX_LENGTH - 1 - ending.length());
    String kept = method.length() > room ? method.substring(0, room) : method;
    return kept + " " + ending;
  }

  /**
   * The identifier the matched route names, or {@code null} for a route that names none (a list or
   * a create) and for a request no route matches, so a caller-chosen path is never stored as a
   * resource (ID-AC-122 (f)). The value is cleaned and cut when the record is built.
   */
  private static String resolveResourceId(Optional<RouteTemplates.MatchedRoute> route) {
    return route.map(RouteTemplates.MatchedRoute::identifier).orElse(null);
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
