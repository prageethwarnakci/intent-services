package com.intentplatform.intentintelligencems.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "intent.observability")
public record ObservabilityProperties(Logging logging, Metrics metrics, Tracing tracing) {

  public ObservabilityProperties {
    logging = logging == null ? new Logging(true, "logstash") : logging;
    metrics = metrics == null ? new Metrics(true, "http://localhost:4318/v1/metrics") : metrics;
    tracing =
        tracing == null ? new Tracing(false, "http://localhost:4318/v1/traces", 1.0d) : tracing;
  }

  public record Logging(boolean structuredJsonEnabled, String consoleFormat) {}

  public record Metrics(boolean otlpExportEnabled, String otlpUrl) {}

  public record Tracing(
      boolean otlpExportEnabled, String otlpEndpoint, double samplingProbability) {}
}
