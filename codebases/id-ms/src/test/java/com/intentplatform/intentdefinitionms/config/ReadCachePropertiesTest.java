package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ReadCachePropertiesTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withConfiguration(
              org.springframework.boot.autoconfigure.AutoConfigurations.of(
                  PropertyPlaceholderAutoConfiguration.class))
          .withUserConfiguration(EnableReadCacheProperties.class);

  @Test
  void reinvalidationDelayIsNotAPropertyAnyMore() {
    // §3.12 Refresh: a write does no cache work, so there is no delayed second clear to time.
    assertThat(ReadCacheProperties.class.getRecordComponents())
        .extracting(java.lang.reflect.RecordComponent::getName)
        .containsExactly("singleResourceTtlSeconds", "listTtlSeconds");
    contextRunner
        .withPropertyValues(
            "intent.cache.single-resource-ttl-seconds=111",
            "intent.cache.list-ttl-seconds=22",
            "intent.cache.reinvalidation-delay-ms=12345")
        .run(
            context -> {
              ReadCacheProperties properties = context.getBean(ReadCacheProperties.class);

              assertThat(properties.singleResourceTtlSeconds()).isEqualTo(111);
              assertThat(properties.listTtlSeconds()).isEqualTo(22);
              assertThat(
                      context.getEnvironment().getProperty("intent.cache.reinvalidation-delay-ms"))
                  .isEqualTo("12345");
              assertThat(properties.toString()).doesNotContain("12345");
            });
  }

  @EnableConfigurationProperties(ReadCacheProperties.class)
  private static class EnableReadCacheProperties {}
}
