package com.intentplatform.intentintelligencems.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(ObservabilityProperties.class)
public class ObservabilityConfiguration {

  @Bean
  ObservabilityReadiness observabilityReadiness(ObservabilityProperties properties) {
    return new ObservabilityReadiness(
        properties.logging().structuredJsonEnabled()
            && "logstash".equals(properties.logging().consoleFormat()),
        properties.metrics().otlpExportEnabled(),
        properties.tracing().otlpExportEnabled());
  }
}
