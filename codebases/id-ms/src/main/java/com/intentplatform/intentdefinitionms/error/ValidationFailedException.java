package com.intentplatform.intentdefinitionms.error;

public class ValidationFailedException extends RuntimeException {

  /** The reason a refusal carries when the caller names none. */
  public static final String DEFAULT_REASON = "VALIDATION_FAILED";

  private final String reason;

  public ValidationFailedException(String message) {
    this(DEFAULT_REASON, message);
  }

  /** A {@code 422 VALIDATION_FAILED} refusal whose {@code reason} says which rule failed. */
  public ValidationFailedException(String reason, String message) {
    super(message);
    this.reason = reason == null || reason.isBlank() ? DEFAULT_REASON : reason;
  }

  public String getReason() {
    return reason;
  }
}
