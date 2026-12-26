package com.intentplatform.intentcontrollerms.config;

public record ObservabilityReadiness(
    boolean structuredLoggingReady, boolean metricsReady, boolean tracingReady) {}
