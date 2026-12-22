package com.intentplatform.intentcontrollerms.client;

public record ActiveSpecificationLookupResult(
    String id, String version, String lifecycleStatus, String expressionSpecificationIri) {

  public boolean isActive() {
    return "ACTIVE".equalsIgnoreCase(lifecycleStatus);
  }
}
