package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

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

  @Test
  void resolvesRealStructuredLoggingFormatFromApplicationYaml() throws Exception {
    YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
    List<PropertySource<?>> propertySources =
        loader.load("application", new FileSystemResource("src/main/resources/application.yml"));

    ConfigurableEnvironment environment = new StandardEnvironment();
    propertySources.forEach(source -> environment.getPropertySources().addLast(source));

    assertThat(environment.getProperty("logging.structured.format.console")).isEqualTo("logstash");
    assertThat(environment.getProperty("logging.structured.format.file")).isEqualTo("logstash");
  }
}
