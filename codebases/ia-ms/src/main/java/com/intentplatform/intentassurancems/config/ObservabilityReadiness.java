package com.intentplatform.intentassurancems.config;

public record ObservabilityReadiness(
    boolean structuredLoggingReady, boolean metricsReady, boolean tracingReady) {}
