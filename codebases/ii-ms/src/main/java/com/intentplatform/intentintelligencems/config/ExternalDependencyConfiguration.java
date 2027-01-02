package com.intentplatform.intentintelligencems.config;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
@EnableConfigurationProperties(ExternalDependencyProperties.class)
public class ExternalDependencyConfiguration {

  @Bean
  ExternalDependencyReadiness externalDependencyReadiness(
      ExternalDependencyProperties properties, Environment environment) {
    List<String> activeDependencies = new ArrayList<>();
    if (properties.postgres().enabled()) {
      activeDependencies.add("postgres");
    }
    if (properties.redis().enabled()) {
      activeDependencies.add("redis");
    }
    if (properties.kafka().enabled()) {
      activeDependencies.add("kafka");
    }
    if (properties.awsSecretsManager().enabled()) {
      activeDependencies.add("aws-secrets-manager");
    }

    boolean localStartupSafe = activeDependencies.isEmpty();
    return new ExternalDependencyReadiness(localStartupSafe, List.copyOf(activeDependencies));
  }
}
