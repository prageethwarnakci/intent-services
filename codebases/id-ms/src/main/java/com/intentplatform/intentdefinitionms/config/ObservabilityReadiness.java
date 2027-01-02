package com.intentplatform.intentdefinitionms.config;

public record ObservabilityReadiness(
    boolean structuredLoggingReady, boolean metricsReady, boolean tracingReady) {}
