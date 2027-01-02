package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ExternalDependencyConfigurationTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner().withUserConfiguration(ExternalDependencyConfiguration.class);

  @Test
  void bindsSafeDefaultsWhenNoPropertiesAreProvided() {
    contextRunner.run(
        context -> {
          assertThat(context).hasSingleBean(ExternalDependencyProperties.class);
          assertThat(context).hasSingleBean(ExternalDependencyReadiness.class);

          ExternalDependencyProperties properties =
              context.getBean(ExternalDependencyProperties.class);
          ExternalDependencyReadiness readiness =
              context.getBean(ExternalDependencyReadiness.class);

          assertThat(properties.requiresExternalInfrastructure()).isFalse();
          assertThat(readiness.localStartupSafe()).isTrue();
          assertThat(readiness.activeDependencies()).isEmpty();
        });
  }

  @Test
  void exposesEnabledDependenciesWhenConfigured() {
    contextRunner
        .withPropertyValues(
            "intent.external.postgres.enabled=true",
            "intent.external.redis.enabled=true",
            "intent.external.kafka.enabled=false",
            "intent.external.aws-secrets-manager.enabled=true")
        .run(
            context -> {
              ExternalDependencyProperties properties =
                  context.getBean(ExternalDependencyProperties.class);
              ExternalDependencyReadiness readiness =
                  context.getBean(ExternalDependencyReadiness.class);

              assertThat(properties.requiresExternalInfrastructure()).isTrue();
              assertThat(readiness.localStartupSafe()).isFalse();
              assertThat(readiness.activeDependencies())
                  .containsExactly("postgres", "redis", "aws-secrets-manager");
            });
  }
}
