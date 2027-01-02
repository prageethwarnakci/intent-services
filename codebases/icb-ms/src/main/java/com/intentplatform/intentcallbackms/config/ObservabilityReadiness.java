package com.intentplatform.intentcallbackms.config;

public record ObservabilityReadiness(
    boolean structuredLoggingReady, boolean metricsReady, boolean tracingReady) {}
