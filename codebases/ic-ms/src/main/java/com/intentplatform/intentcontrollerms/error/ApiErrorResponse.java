package com.intentplatform.intentcontrollerms.error;

import com.fasterxml.jackson.annotation.JsonProperty;

public record ApiErrorResponse(
    String code,
    String reason,
    String message,
    int status,
    String referenceError,
    @JsonProperty("@type") String type) {}
