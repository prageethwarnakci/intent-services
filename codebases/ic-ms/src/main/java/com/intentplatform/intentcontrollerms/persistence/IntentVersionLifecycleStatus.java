package com.intentplatform.intentcontrollerms.persistence;

import java.util.Arrays;

public enum IntentVersionLifecycleStatus {
  ACKNOWLEDGED("Acknowledged"),
  IN_PROGRESS("InProgress"),
  ACTIVE("Active"),
  STANDBY("Standby"),
  DEGRADED("Degraded"),
  PAUSED("Paused"),
  REJECTED("Rejected"),
  FAILED("Failed"),
  TERMINATED("Terminated"),
  RETIRED("Retired");

  private final String externalValue;

  IntentVersionLifecycleStatus(String externalValue) {
    this.externalValue = externalValue;
  }

  public String externalValue() {
    return externalValue;
  }

  public static IntentVersionLifecycleStatus fromExternalValue(String value) {
    return Arrays.stream(values())
        .filter(status -> status.externalValue.equalsIgnoreCase(value))
        .findFirst()
        .orElseThrow(
            () -> new IllegalArgumentException("Unknown Intent version lifecycleStatus: " + value));
  }
}
