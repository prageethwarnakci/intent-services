package com.intentplatform.intentcontrollerms.error;

public class ValidationFailedException extends RuntimeException {

  private final String reason;

  public ValidationFailedException(String reason, String message) {
    super(message);
    this.reason = reason;
  }

  public String getReason() {
    return reason;
  }
}
