package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class KafkaTopicDefaultTest {

  private static final String GOVERNED_TOPIC = "t7.intent.management.events";

  @Test
  void javaDefaultTopicIsTheGovernedTopic() {
    ExternalDependencyProperties properties =
        new ExternalDependencyProperties(null, null, null, null);

    assertThat(properties.kafka().topicPrefix()).isEqualTo(GOVERNED_TOPIC);
  }

  @Test
  void packagedApplicationYmlBindsTheGovernedTopic() {
    new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(Config.class)
        .run(
            context ->
                assertThat(
                        context.getBean(ExternalDependencyProperties.class).kafka().topicPrefix())
                    .isEqualTo(GOVERNED_TOPIC));
  }

  @EnableConfigurationProperties(ExternalDependencyProperties.class)
  static class Config {}
}
