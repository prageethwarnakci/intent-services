package com.intentplatform.intentdefinitionms.error;

import com.intentplatform.intentdefinitionms.logging.LogValues;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.persistence.IdMsMetricsService;
import com.intentplatform.intentdefinitionms.security.GroupAccessDeniedException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.jpa.JpaSystemException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
  private static final String CONTENT_LANGUAGE = HttpHeaders.CONTENT_LANGUAGE;
  private static final String PLATFORM_EXTENSION = "X-Platform-Extension";
  private static final String PLATFORM_EXT_VALUE = "true";
  private static final String CACHE_CONTROL = HttpHeaders.CACHE_CONTROL;
  private static final int MAX_CAUSE_DEPTH = 32;
  private static final int MAX_SUPPRESSED_REFERENCES = 128;
  private final IdMsAuditService auditService;
  private final IdMsMetricsService metricsService;

  public GlobalExceptionHandler(IdMsAuditService auditService, IdMsMetricsService metricsService) {
    this.auditService = auditService;
    this.metricsService = metricsService;
  }

  @ExceptionHandler(ServiceException.class)
  public ResponseEntity<ApiErrorResponse> handleServiceException(
      ServiceException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "BAD_REQUEST");
    return buildResponse(
        HttpStatus.BAD_REQUEST.value(), "BAD_REQUEST", "BAD_REQUEST", exception.getMessage());
  }

  // A server-side defect (ID-AC-092): the body is the generic 4.4 response, so no stored text or
  // exception message reaches the caller; the cause is logged like the catch-all's. The failure
  // record follows specification section 3.18, "A server error".
  @ExceptionHandler(InternalFaultException.class)
  public ResponseEntity<ApiErrorResponse> handleInternalFault(
      InternalFaultException exception, HttpServletRequest request) {
    auditService.recordServerError(request);
    return unexpectedErrorResponse(exception, request);
  }

  @ExceptionHandler(ResourceNotFoundException.class)
  public ResponseEntity<ApiErrorResponse> handleResourceNotFound(
      ResourceNotFoundException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "INTENT_SPECIFICATION_NOT_FOUND");
    return buildResponse(
        HttpStatus.NOT_FOUND.value(),
        "RESOURCE_NOT_FOUND",
        "INTENT_SPECIFICATION_NOT_FOUND",
        exception.getMessage());
  }

  @ExceptionHandler(PreconditionRequiredException.class)
  public ResponseEntity<ApiErrorResponse> handlePreconditionRequired(
      PreconditionRequiredException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "IF_MATCH_REQUIRED");
    return buildResponse(428, "PRECONDITION_REQUIRED", "IF_MATCH_REQUIRED", exception.getMessage());
  }

  @ExceptionHandler(PreconditionFailedException.class)
  public ResponseEntity<ApiErrorResponse> handlePreconditionFailed(
      PreconditionFailedException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "ETAG_MISMATCH");
    return buildResponse(
        HttpStatus.PRECONDITION_FAILED.value(),
        "PRECONDITION_FAILED",
        "ETAG_MISMATCH",
        exception.getMessage());
  }

  @ExceptionHandler(InvalidLifecycleTransitionException.class)
  public ResponseEntity<ApiErrorResponse> handleInvalidLifecycleTransition(
      InvalidLifecycleTransitionException exception, HttpServletRequest request) {
    auditService.recordFailure(request, exception.getReasonCode());
    return buildResponse(
        HttpStatus.CONFLICT.value(),
        "INVALID_LIFECYCLE_TRANSITION",
        exception.getReasonCode(),
        exception.getMessage());
  }

  @ExceptionHandler(VersionConflictException.class)
  public ResponseEntity<ApiErrorResponse> handleVersionConflict(
      VersionConflictException exception, HttpServletRequest request) {
    auditService.recordFailure(request, exception.getReasonCode());
    return buildResponse(
        HttpStatus.CONFLICT.value(),
        "VERSION_CONFLICT",
        exception.getReasonCode(),
        exception.getMessage());
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<ApiErrorResponse> handleDataIntegrityViolation(
      DataIntegrityViolationException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "VERSION_CONFLICT");
    return buildResponse(
        HttpStatus.CONFLICT.value(),
        "VERSION_CONFLICT",
        "VERSION_CONFLICT",
        "The requested specification version or active lineage conflicts with existing data.");
  }

  @ExceptionHandler({
    HttpMessageNotReadableException.class,
    MethodArgumentTypeMismatchException.class,
    MissingServletRequestParameterException.class
  })
  public ResponseEntity<ApiErrorResponse> handleInvalidRequestStructure(
      Exception exception, HttpServletRequest request) {
    if (isUnpairedSurrogateInAttributeName(exception)) {
      // The JSON parser is the first to see it; the criterion answers it as any other body that
      // holds a character the database cannot store (ID-AC-103).
      return handleValidationFailed(
          new ValidationFailedException(
              "No attribute name or string value may hold the character U+0000 or an unpaired"
                  + " surrogate."),
          request);
    }
    auditService.recordFailure(request, "BAD_REQUEST");
    return buildResponse(
        HttpStatus.BAD_REQUEST.value(),
        "BAD_REQUEST",
        "BAD_REQUEST",
        "The request body or parameters are invalid.");
  }

  /**
   * True when the parser refused the body because an attribute name holds an unpaired surrogate:
   * the parse failure then names a surrogate and a field name. Every other parse failure is not.
   */
  private static boolean isUnpairedSurrogateInAttributeName(Throwable exception) {
    for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
      if (cause instanceof com.fasterxml.jackson.core.JsonParseException) {
        String message = cause.getMessage();
        return message != null && message.contains("surrogate") && message.contains("field name");
      }
    }
    return false;
  }

  @ExceptionHandler(ImmutableResourceException.class)
  public ResponseEntity<ApiErrorResponse> handleImmutableResource(
      ImmutableResourceException exception, HttpServletRequest request) {
    auditService.recordFailure(request, exception.getReasonCode());
    return buildResponse(
        HttpStatus.CONFLICT.value(),
        "RESOURCE_IMMUTABLE",
        exception.getReasonCode(),
        exception.getMessage());
  }

  @ExceptionHandler(ValidationFailedException.class)
  public ResponseEntity<ApiErrorResponse> handleValidationFailed(
      ValidationFailedException exception, HttpServletRequest request) {
    metricsService.recordValidationFailure();
    auditService.recordFailure(request, exception.getReason());
    return buildResponse(422, "VALIDATION_FAILED", exception.getReason(), exception.getMessage());
  }

  @ExceptionHandler(VersionLimitExceededException.class)
  public ResponseEntity<ApiErrorResponse> handleVersionLimitExceeded(
      VersionLimitExceededException exception, HttpServletRequest request) {
    metricsService.recordValidationFailure();
    auditService.recordFailure(request, "VERSION_LIMIT_EXCEEDED");
    return buildResponse(
        422, "VALIDATION_FAILED", "VERSION_LIMIT_EXCEEDED", exception.getMessage());
  }

  @ExceptionHandler(SpecKeyTooLongException.class)
  public ResponseEntity<ApiErrorResponse> handleSpecKeyTooLong(
      SpecKeyTooLongException exception, HttpServletRequest request) {
    metricsService.recordValidationFailure();
    auditService.recordFailure(request, "SPEC_KEY_TOO_LONG");
    return buildResponse(422, "VALIDATION_FAILED", "SPEC_KEY_TOO_LONG", exception.getMessage());
  }

  @ExceptionHandler(AuthenticationException.class)
  public ResponseEntity<ApiErrorResponse> handleAuthenticationRequired(
      AuthenticationException exception, HttpServletRequest request) {
    // No audit record: a request answered 401 writes none (specification section 3.18).
    HttpHeaders challenge = new HttpHeaders();
    challenge.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    return buildResponse(
        HttpStatus.UNAUTHORIZED.value(),
        "UNAUTHORIZED",
        "AUTHENTICATION_REQUIRED",
        "Authentication is required to access this resource.",
        challenge);
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<ApiErrorResponse> handleAccessDenied(
      AccessDeniedException exception, HttpServletRequest request) {
    // A refusal by the group binding in the service layer carries its group reason; every other
    // denial reaching here is a role denial.
    String reason =
        exception instanceof GroupAccessDeniedException groupDenial
            ? groupDenial.reason().name()
            : "INSUFFICIENT_ROLE";
    auditService.recordFailure(request, reason);
    return buildResponse(
        HttpStatus.FORBIDDEN.value(),
        "FORBIDDEN",
        reason,
        "The caller is not authorised to perform this operation.");
  }

  // CannotCreateTransactionException is listed because a request that cannot get a pooled
  // connection in time fails with it, and a missing connection is a database outage.
  @ExceptionHandler({
    DependencyUnavailableException.class,
    DataAccessException.class,
    JpaSystemException.class,
    CannotCreateTransactionException.class
  })
  public ResponseEntity<ApiErrorResponse> handleDependencyUnavailable(
      Exception exception, HttpServletRequest request) {
    PessimisticLockingFailureException lostLock = findLostLock(exception);
    if (lostLock != null) {
      return handlePessimisticLockingFailure(lostLock, request);
    }
    metricsService.recordDbError();
    metricsService.recordDbCircuitBreakerOpen();
    auditService.recordFailure(request, "ID_MS_DATABASE_UNAVAILABLE");
    return buildResponse(
        HttpStatus.SERVICE_UNAVAILABLE.value(),
        "SERVICE_UNAVAILABLE",
        "ID_MS_DATABASE_UNAVAILABLE",
        "IntentSpecification service is temporarily unavailable because the persistence layer cannot be accessed.",
        30);
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  public ResponseEntity<ApiErrorResponse> handleMediaTypeNotSupported(
      HttpMediaTypeNotSupportedException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "UNSUPPORTED_MEDIA_TYPE");
    return buildResponse(
        HttpStatus.UNSUPPORTED_MEDIA_TYPE.value(),
        "UNSUPPORTED_MEDIA_TYPE",
        "UNSUPPORTED_MEDIA_TYPE",
        "The request's Content-Type is not supported for this operation.");
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(
      HttpRequestMethodNotSupportedException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "METHOD_NOT_ALLOWED");
    HttpHeaders headers = new HttpHeaders();
    if (exception.getSupportedHttpMethods() != null) {
      headers.setAllow(exception.getSupportedHttpMethods());
    }
    return buildResponse(
        HttpStatus.METHOD_NOT_ALLOWED.value(),
        "METHOD_NOT_ALLOWED",
        "METHOD_NOT_ALLOWED",
        "The HTTP method is not supported for this route.",
        headers);
  }

  @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
  public ResponseEntity<ApiErrorResponse> handleMediaTypeNotAcceptable(
      HttpMediaTypeNotAcceptableException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "NOT_ACCEPTABLE");
    return buildResponse(
        HttpStatus.NOT_ACCEPTABLE.value(),
        "NOT_ACCEPTABLE",
        "NOT_ACCEPTABLE",
        "None of the media types requested in the Accept header are supported.");
  }

  @ExceptionHandler(NoResourceFoundException.class)
  public ResponseEntity<ApiErrorResponse> handleNoResourceFound(
      NoResourceFoundException exception, HttpServletRequest request) {
    auditService.recordFailure(request, "ROUTE_NOT_FOUND");
    return buildResponse(
        HttpStatus.NOT_FOUND.value(),
        "RESOURCE_NOT_FOUND",
        "ROUTE_NOT_FOUND",
        "No route matches the requested path.");
  }

  @ExceptionHandler(PessimisticLockingFailureException.class)
  public ResponseEntity<ApiErrorResponse> handlePessimisticLockingFailure(
      PessimisticLockingFailureException exception, HttpServletRequest request) {
    // A lost row lock (lock-wait timeout or deadlock victim) means a competing request changed the
    // same IntentSpecification, so it is a retryable conflict, not a database outage: the outage
    // counters are not touched and no Retry-After is sent.
    auditService.recordFailure(request, "CONCURRENT_MODIFICATION");
    return buildResponse(
        HttpStatus.CONFLICT.value(),
        "CONCURRENT_MODIFICATION",
        "CONCURRENT_MODIFICATION",
        "The request conflicted with a concurrent change to the same IntentSpecification and was not applied. Re-read the resource and retry with its current ETag.");
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiErrorResponse> handleUnexpectedException(
      Exception exception, HttpServletRequest request) {
    PessimisticLockingFailureException lostLock = findLostLock(exception);
    if (lostLock != null) {
      return handlePessimisticLockingFailure(lostLock, request);
    }
    if (hasQueryTimeoutInChain(exception)) {
      // A statement cancelled by the statement_timeout, reported by a failed commit: the same
      // database-unavailable answer as one reported by the query itself (ID-AC-114).
      return handleDependencyUnavailable(exception, request);
    }
    auditService.recordServerError(request);
    return unexpectedErrorResponse(exception, request);
  }

  private ResponseEntity<ApiErrorResponse> unexpectedErrorResponse(
      Exception exception, HttpServletRequest request) {
    log.error(
        "Unexpected error handling {} {}: {}",
        request.getMethod(),
        LogValues.storable(request.getRequestURI()),
        describeWithoutMessages(exception));
    return buildResponse(
        HttpStatus.INTERNAL_SERVER_ERROR.value(),
        "INTERNAL_ERROR",
        "UNEXPECTED_ERROR",
        "An unexpected server error occurred while processing the request.");
  }

  // Spring resolves the handler from the outermost exception and only looks at its causes when no
  // handler matches that type, so a lost lock wrapped by another exception would reach the
  // dependency-unavailable or catch-all handler. The specification promises the concurrent
  // modification response for every lost lock, so those two handlers ask this method first. The
  // walk is bounded (a lock failure is at most a few wrappers deep) and tracks visited exceptions
  // by identity so a cause cycle or a pathologically deep chain cannot hang or overflow the stack.
  private static boolean hasQueryTimeoutInChain(Throwable exception) {
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    Throwable current = exception;
    for (int depth = 0; current != null && depth <= MAX_CAUSE_DEPTH; depth++) {
      if (!visited.add(current)) {
        return false;
      }
      if (current instanceof QueryTimeoutException) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static PessimisticLockingFailureException findLostLock(Throwable exception) {
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    Throwable current = exception;
    for (int depth = 0; current != null && depth <= MAX_CAUSE_DEPTH; depth++) {
      if (!visited.add(current)) {
        return null;
      }
      if (current instanceof PessimisticLockingFailureException lostLock) {
        return lostLock;
      }
      current = current.getCause();
    }
    return null;
  }

  // Exception messages can carry credentials, tokens or connection strings, so the log renders the
  // class names and stack frames of the exception, its causes and then its suppressed exceptions
  // itself instead of handing the throwable to the logger. The cause chain is rendered before any
  // suppressed exception so the root cause is never crowded out. At most MAX_CAUSE_DEPTH
  // exceptions are rendered, each once (tracked by identity so a cycle cannot hang or overflow the
  // stack), and a final line says when anything was left out. The same suppressed exception can be
  // listed many times, so at most MAX_SUPPRESSED_REFERENCES suppressed references are inspected in
  // total, rendered or not. Throwable.getSuppressed() copies the whole array before the loop can
  // stop, which is an accepted JDK limit.
  private static String describeWithoutMessages(Throwable exception) {
    Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Throwable> rendered = new ArrayList<>();
    boolean omitted = !appendCauseChain(exception, visited, rendered);
    int inspected = 0;
    for (int i = 0; i < rendered.size() && !omitted; i++) {
      for (Throwable suppressed : rendered.get(i).getSuppressed()) {
        if (inspected == MAX_SUPPRESSED_REFERENCES) {
          omitted = true;
          break;
        }
        inspected++;
        if (!appendCauseChain(suppressed, visited, rendered)) {
          omitted = true;
          break;
        }
      }
    }
    StringBuilder text = new StringBuilder();
    for (Throwable current : rendered) {
      text.append('\n').append(current.getClass().getName());
      for (StackTraceElement frame : current.getStackTrace()) {
        text.append("\n\tat ").append(frame);
      }
    }
    if (omitted) {
      text.append("\n... further exceptions omitted");
    }
    return text.toString();
  }

  // Returns false when an exception that has not been rendered yet did not fit under the bound.
  private static boolean appendCauseChain(
      Throwable start, Set<Throwable> visited, List<Throwable> rendered) {
    for (Throwable current = start; current != null; current = current.getCause()) {
      if (!visited.add(current)) {
        return true;
      }
      if (rendered.size() >= MAX_CAUSE_DEPTH) {
        return false;
      }
      rendered.add(current);
    }
    return true;
  }

  private ResponseEntity<ApiErrorResponse> buildResponse(
      int status, String code, String reason, String message) {
    return buildResponse(status, code, reason, message, (Integer) null);
  }

  private ResponseEntity<ApiErrorResponse> buildResponse(
      int status, String code, String reason, String message, Integer retryAfter) {
    ApiErrorResponse body =
        new ApiErrorResponse(code, reason, message, status, referenceErrorFor(code), "Error");
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON)
        .header(CONTENT_LANGUAGE, "en-AU")
        .header(PLATFORM_EXTENSION, PLATFORM_EXT_VALUE)
        .header(CACHE_CONTROL, "no-store")
        .headers(retryAfter == null ? HttpHeaders.EMPTY : retryHeaders(retryAfter))
        .body(body);
  }

  private ResponseEntity<ApiErrorResponse> buildResponse(
      int status, String code, String reason, String message, HttpHeaders extraHeaders) {
    ApiErrorResponse body =
        new ApiErrorResponse(code, reason, message, status, referenceErrorFor(code), "Error");
    return ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_JSON)
        .header(CONTENT_LANGUAGE, "en-AU")
        .header(PLATFORM_EXTENSION, PLATFORM_EXT_VALUE)
        .header(CACHE_CONTROL, "no-store")
        .headers(extraHeaders)
        .body(body);
  }

  private HttpHeaders retryHeaders(Integer retryAfter) {
    HttpHeaders headers = new HttpHeaders();
    headers.add(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
    return headers;
  }

  private String referenceErrorFor(String code) {
    return "https://ime.example.com.au/errors/" + code;
  }
}
