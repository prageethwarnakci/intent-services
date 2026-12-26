package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;

@SpringBootTest(properties = "spring.profiles.active=local")
class LocalProfileStartupTest {

  @Autowired private ExternalDependencyReadiness readiness;
  @Autowired private Environment environment;
  @Autowired private ApplicationContext context;

  @Test
  void localProfileStartsWithoutExternalInfrastructure() {
    assertThat(readiness.localStartupSafe()).isTrue();
    assertThat(readiness.activeDependencies()).isEmpty();
    assertThat(environment.getProperty("spring.cloud.aws.secretsmanager.enabled", Boolean.class))
        .isFalse();
  }

  @Test
  void localProfileDoesNotAutoConfigureSecretsManagerClient() throws ClassNotFoundException {
    // pom.xml has no AWS SDK dependency yet (developer adds it next), so this cannot reference
    // software.amazon.awssdk.services.secretsmanager.SecretsManagerClient directly without a
    // compile error; resolve it reflectively so the assertion still fails meaningfully today and
    // continues to hold once the dependency and property bridge both land.
    Class<?> secretsManagerClientClass =
        Class.forName("software.amazon.awssdk.services.secretsmanager.SecretsManagerClient");
    assertThat(context.getBeanNamesForType(secretsManagerClientClass)).isEmpty();
  }
}
