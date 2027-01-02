package com.intentplatform.intentdefinitionms.error;

public class ImmutableResourceException extends RuntimeException {

  public static final String ACTIVE_OR_RETIRED_IMMUTABLE_REASON =
      "ACTIVE_OR_RETIRED_SPECIFICATION_IMMUTABLE";
  public static final String DELETE_NOT_ALLOWED_REASON = "SPECIFICATION_DELETE_NOT_ALLOWED";

  private final String reasonCode;

  public ImmutableResourceException(String message) {
    this(message, ACTIVE_OR_RETIRED_IMMUTABLE_REASON);
  }

  public ImmutableResourceException(String message, String reasonCode) {
    super(message);
    this.reasonCode = reasonCode;
  }

  public String getReasonCode() {
    return reasonCode;
  }
}
