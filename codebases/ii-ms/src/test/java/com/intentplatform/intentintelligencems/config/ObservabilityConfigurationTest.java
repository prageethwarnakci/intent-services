package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ObservabilityConfigurationTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner().withUserConfiguration(ObservabilityConfiguration.class);

  @Test
  void loadsDefaultObservabilityReadiness() {
    contextRunner.run(
        context -> {
          ObservabilityProperties properties = context.getBean(ObservabilityProperties.class);
          ObservabilityReadiness readiness = context.getBean(ObservabilityReadiness.class);

          assertThat(properties.logging().structuredJsonEnabled()).isTrue();
          assertThat(properties.logging().consoleFormat()).isEqualTo("logstash");
          assertThat(properties.metrics().otlpExportEnabled()).isTrue();
          assertThat(properties.tracing().otlpExportEnabled()).isFalse();
          assertThat(readiness.structuredLoggingReady()).isTrue();
          assertThat(readiness.metricsReady()).isTrue();
          assertThat(readiness.tracingReady()).isFalse();
        });
  }

  @Test
  void honorsExplicitTracingAndLoggingFlags() {
    contextRunner
        .withPropertyValues(
            "intent.observability.logging.structured-json-enabled=false",
            "intent.observability.logging.console-format=json",
            "intent.observability.metrics.otlp-export-enabled=false",
            "intent.observability.tracing.otlp-export-enabled=true")
        .run(
            context -> {
              ObservabilityReadiness readiness = context.getBean(ObservabilityReadiness.class);

              assertThat(readiness.structuredLoggingReady()).isFalse();
              assertThat(readiness.metricsReady()).isFalse();
              assertThat(readiness.tracingReady()).isTrue();
            });
  }
}
