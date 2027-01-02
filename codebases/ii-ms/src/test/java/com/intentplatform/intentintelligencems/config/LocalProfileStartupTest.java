package com.intentplatform.intentintelligencems.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentintelligencems.adapter.client.AdapterResponseReader.SizeSeam;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

@SpringBootTest(properties = "spring.profiles.active=local")
class LocalProfileStartupTest {

  @Autowired private ExternalDependencyReadiness readiness;
  @Autowired private ApplicationContext context;

  @Test
  void localProfileStartsWithoutExternalInfrastructure() {
    assertThat(readiness.localStartupSafe()).isTrue();
    assertThat(readiness.activeDependencies()).isEmpty();
  }

  @Test
  void applicationContextHoldsTheAdapterResponseSizeCap() {
    assertThat(context.getBeansOfType(SizeSeam.class)).hasSize(1);
  }
}
