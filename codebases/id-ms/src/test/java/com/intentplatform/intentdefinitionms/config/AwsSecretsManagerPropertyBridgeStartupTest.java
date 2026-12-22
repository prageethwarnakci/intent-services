package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

@SpringBootTest(
    properties = {
      "spring.profiles.active=local",
      "intent.external.aws-secrets-manager.enabled=true"
    })
class AwsSecretsManagerPropertyBridgeStartupTest {

  @Autowired private Environment environment;

  @Test
  void enablingIntentFlagBridgesToSpringCloudAwsProperty() {
    assertThat(environment.getProperty("spring.cloud.aws.secretsmanager.enabled", Boolean.class))
        .isTrue();
  }
}
