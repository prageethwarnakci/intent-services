package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * IC-AC-020: IC MS uses the main internal topic {@code t7.intent.management.events} by default. The
 * value of {@code intent.external.kafka.topic-prefix} is the whole topic name, used verbatim.
 */
class KafkaTopicDefaultTest {

  private static final String GOVERNED_TOPIC = "t7.intent.management.events";

  @Test
  @DisplayName("IC-AC-020: the Java default topic is the governed topic")
  void javaDefaultTopicIsTheGovernedTopic() {
    ExternalDependencyProperties properties =
        new ExternalDependencyProperties(null, null, null, null);

    assertThat(properties.kafka().topicPrefix()).isEqualTo(GOVERNED_TOPIC);
  }

  @Test
  @DisplayName("IC-AC-020: the packaged application.yml binds the governed topic")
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
