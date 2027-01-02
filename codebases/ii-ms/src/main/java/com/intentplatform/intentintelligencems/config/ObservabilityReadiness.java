package com.intentplatform.intentintelligencems.config;

public record ObservabilityReadiness(
    boolean structuredLoggingReady, boolean metricsReady, boolean tracingReady) {}
