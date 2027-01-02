package com.intentplatform.intentcontrollerms.error;

import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupUnavailableException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.orm.jpa.JpaSystemException;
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

  private static final String PLATFORM_EXTENSION = "X-Platform-Extension";

  @ExceptionHandler(ServiceException.class)
  public ResponseEntity<ApiErrorResponse> handleServiceException(ServiceException exception) {
    return buildResponse(
        HttpStatus.BAD_REQUEST.value(), "BAD_REQUEST", "BAD_REQUEST", exception.getMessage());
  }

  @ExceptionHandler(ValidationFailedException.class)
  public ResponseEntity<ApiErrorResponse> handleValidationFailed(
      ValidationFailedException exception) {
    return buildResponse(422, "VALIDATION_FAILED", exception.getReason(), exception.getMessage());
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ApiErrorResponse> handleInvalidRequestStructure() {
    return buildResponse(
        HttpStatus.BAD_REQUEST.value(),
        "BAD_REQUEST",
        "BAD_REQUEST",
        "The request body is invalid or could not be read.");
  }

  @ExceptionHandler({
    MethodArgumentTypeMismatchException.class,
    MissingServletRequestParameterException.class
  })
  public ResponseEntity<ApiErrorResponse> handleInvalidRequestParameters() {
    return buildResponse(
        HttpStatus.BAD_REQUEST.value(),
        "BAD_REQUEST",
        "BAD_REQUEST",
        "The request body or parameters are invalid.");
  }

  @ExceptionHandler({DataAccessException.class, JpaSystemException.class})
  public ResponseEntity<ApiErrorResponse> handleDependencyUnavailable() {
    return buildResponse(
        HttpStatus.SERVICE_UNAVAILABLE.value(),
        "SERVICE_UNAVAILABLE",
        "IC_MS_DATABASE_UNAVAILABLE",
        "Intent service is temporarily unavailable because the persistence layer cannot be accessed.",
        30);
  }

  @ExceptionHandler(IdMsSpecificationLookupUnavailableException.class)
  public ResponseEntity<ApiErrorResponse> handleIdMsLookupUnavailable(
      IdMsSpecificationLookupUnavailableException exception) {
    return buildResponse(
        HttpStatus.SERVICE_UNAVAILABLE.value(),
        "SERVICE_UNAVAILABLE",
        "INTENT_SPECIFICATION_LOOKUP_UNAVAILABLE",
        exception.getMessage(),
        30);
  }

  @ExceptionHandler(ResourceNotFoundException.class)
  public ResponseEntity<ApiErrorResponse> handleResourceNotFound(
      ResourceNotFoundException exception) {
    return buildResponse(
        HttpStatus.NOT_FOUND.value(),
        "RESOURCE_NOT_FOUND",
        exception.getReason(),
        exception.getMessage());
  }

  @ExceptionHandler(PreconditionRequiredException.class)
  public ResponseEntity<ApiErrorResponse> handlePreconditionRequired(
      PreconditionRequiredException exception) {
    return buildResponse(428, "PRECONDITION_REQUIRED", "IF_MATCH_REQUIRED", exception.getMessage());
  }

  @ExceptionHandler(PreconditionFailedException.class)
  public ResponseEntity<ApiErrorResponse> handlePreconditionFailed(
      PreconditionFailedException exception) {
    return buildResponse(
        HttpStatus.PRECONDITION_FAILED.value(),
        "PRECONDITION_FAILED",
        "ETAG_MISMATCH",
        exception.getMessage());
  }

  /**
   * CR-012: {@code IntentRecord} and {@code EventSubscriptionRecord} now carry a JPA
   * {@code @Version} column, so a genuine concurrent write race between two unsafe requests that
   * both passed the application-level {@code If-Match} check (because both read the same
   * pre-conflict etag before either committed) is caught here instead of silently applying a lost
   * update. Must be declared as a handler more specific than the {@code DataAccessException} one
   * below -- Spring resolves by most-specific type, so this takes precedence regardless of source
   * order -- or this would otherwise surface as a misleading 503 "database unavailable" rather than
   * the 412 the client actually needs to know to re-fetch and retry.
   */
  @ExceptionHandler(ObjectOptimisticLockingFailureException.class)
  public ResponseEntity<ApiErrorResponse> handleOptimisticLockingFailure() {
    return buildResponse(
        HttpStatus.PRECONDITION_FAILED.value(),
        "PRECONDITION_FAILED",
        "ETAG_MISMATCH",
        "The resource was modified concurrently by another request. Re-fetch the current"
            + " representation and retry with its ETag.");
  }

  @ExceptionHandler(InvalidStateTransitionException.class)
  public ResponseEntity<ApiErrorResponse> handleInvalidStateTransition(
      InvalidStateTransitionException exception) {
    return buildResponse(
        HttpStatus.CONFLICT.value(),
        "INVALID_STATE_TRANSITION",
        exception.getReason(),
        exception.getMessage());
  }

  @ExceptionHandler(NoResourceFoundException.class)
  public ResponseEntity<ApiErrorResponse> handleNoResourceFound() {
    return buildResponse(
        HttpStatus.NOT_FOUND.value(),
        "RESOURCE_NOT_FOUND",
        "ROUTE_NOT_FOUND",
        "No route matches the requested path.");
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<ApiErrorResponse> handleMethodNotSupported(
      HttpRequestMethodNotSupportedException exception) {
    ResponseEntity<ApiErrorResponse> response =
        buildResponse(
            HttpStatus.METHOD_NOT_ALLOWED.value(),
            "METHOD_NOT_ALLOWED",
            "METHOD_NOT_ALLOWED",
            "The HTTP method is not supported for this route.");
    if (exception.getSupportedHttpMethods() == null) {
      return response;
    }
    HttpHeaders headers = new HttpHeaders();
    headers.putAll(response.getHeaders());
    headers.setAllow(exception.getSupportedHttpMethods());
    return new ResponseEntity<>(response.getBody(), headers, response.getStatusCode());
  }

  @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
  public ResponseEntity<ApiErrorResponse> handleMediaTypeNotSupported() {
    return buildResponse(
        HttpStatus.UNSUPPORTED_MEDIA_TYPE.value(),
        "UNSUPPORTED_MEDIA_TYPE",
        "UNSUPPORTED_MEDIA_TYPE",
        "The request's Content-Type is not supported for this operation.");
  }

  @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
  public ResponseEntity<ApiErrorResponse> handleMediaTypeNotAcceptable() {
    return buildResponse(
        HttpStatus.NOT_ACCEPTABLE.value(),
        "NOT_ACCEPTABLE",
        "NOT_ACCEPTABLE",
        "None of the media types requested in the Accept header are supported.");
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiErrorResponse> handleUnexpectedException() {
    return buildResponse(
        HttpStatus.INTERNAL_SERVER_ERROR.value(),
        "INTERNAL_ERROR",
        "UNEXPECTED_ERROR",
        "An unexpected server error occurred while processing the request.");
  }

  private ResponseEntity<ApiErrorResponse> buildResponse(
      int status, String code, String reason, String message) {
    return buildResponse(status, code, reason, message, null);
  }

  private ResponseEntity<ApiErrorResponse> buildResponse(
      int status, String code, String reason, String message, Integer retryAfter) {
    ApiErrorResponse body =
        new ApiErrorResponse(code, reason, message, status, referenceErrorFor(code), "Error");
    ResponseEntity.BodyBuilder builder =
        ResponseEntity.status(status)
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CONTENT_LANGUAGE, "en-AU")
            .header(PLATFORM_EXTENSION, "false")
            .header(HttpHeaders.CACHE_CONTROL, "no-store");
    if (retryAfter != null) {
      builder = builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
    }
    return builder.body(body);
  }

  private String referenceErrorFor(String code) {
    return "https://ime.example.com.au/errors/" + code;
  }
}
