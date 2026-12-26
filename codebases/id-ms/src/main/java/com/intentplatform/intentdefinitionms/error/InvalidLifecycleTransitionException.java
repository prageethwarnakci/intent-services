package com.intentplatform.intentdefinitionms.error;

public class InvalidLifecycleTransitionException extends RuntimeException {

  public static final String ACTIVATION_NOT_ALLOWED_REASON =
      "INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED";
  public static final String RETIREMENT_NOT_ALLOWED_REASON =
      "INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED";

  private final String reasonCode;

  public InvalidLifecycleTransitionException(String message) {
    this(message, RETIREMENT_NOT_ALLOWED_REASON);
  }

  public InvalidLifecycleTransitionException(String message, String reasonCode) {
    super(message);
    this.reasonCode = reasonCode;
  }

  public String getReasonCode() {
    return reasonCode;
  }
}
