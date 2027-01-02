package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

@SpringBootTest(properties = "spring.profiles.active=local")
class LocalProfileStartupTest {

  @Autowired private ExternalDependencyReadiness readiness;
  @Autowired private Environment environment;
  @Autowired private ApplicationContext context;

  @Test
  void localProfileStartsWithoutExternalInfrastructure() {
    assertThat(readiness.localStartupSafe()).isTrue();
    assertThat(readiness.activeDependencies()).isEmpty();
    assertThat(environment.getProperty("spring.jpa.open-in-view", Boolean.class)).isFalse();
    assertThat(environment.getProperty("spring.cloud.aws.secretsmanager.enabled", Boolean.class))
        .isFalse();
  }

  @Test
  void localProfileDoesNotAutoConfigureSecretsManagerClient() {
    assertThatThrownBy(() -> context.getBean(SecretsManagerClient.class))
        .isInstanceOf(NoSuchBeanDefinitionException.class);
  }
}
