package com.intentplatform.intentcontrollerms.persistence;

import java.util.Arrays;

public enum IntentLifecycleStatus {
  DRAFT("Draft"),
  ACKNOWLEDGED("Acknowledged"),
  IN_PROGRESS("InProgress"),
  ACTIVE("Active"),
  DEGRADED("Degraded"),
  PAUSED("Paused"),
  REJECTED("Rejected"),
  FAILED("Failed"),
  TERMINATED("Terminated");

  private final String externalValue;

  IntentLifecycleStatus(String externalValue) {
    this.externalValue = externalValue;
  }

  public String externalValue() {
    return externalValue;
  }

  public static IntentLifecycleStatus fromExternalValue(String value) {
    return Arrays.stream(values())
        .filter(status -> status.externalValue.equalsIgnoreCase(value))
        .findFirst()
        .orElseThrow(
            () -> new IllegalArgumentException("Unknown Intent lifecycleStatus: " + value));
  }
}
