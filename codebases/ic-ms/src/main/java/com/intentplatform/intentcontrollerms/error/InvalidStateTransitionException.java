package com.intentplatform.intentcontrollerms.error;

public class InvalidStateTransitionException extends RuntimeException {

  private final String reason;

  public InvalidStateTransitionException(String reason, String message) {
    super(message);
    this.reason = reason;
  }

  public String getReason() {
    return reason;
  }
}
