package com.intentplatform.intentdefinitionms.security;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.IntervalTask;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * The scheduled reconciliation of the service key cache, on a deployed tier only (see {@link
 * SecurityTier}); the local tier has no cache to reconcile. The first run is one interval after
 * start-up: the cache starts cold and fetches a key on its first use.
 */
@Configuration(proxyBeanMethods = false)
@Profile(SecurityTier.DEPLOYED)
@EnableConfigurationProperties(ServiceJwtProperties.class)
class ServiceKeyReconciliationConfiguration implements SchedulingConfigurer {

  private final ServiceKeyReconciliation reconciliation;
  private final Duration interval;

  ServiceKeyReconciliationConfiguration(
      ServiceKeyReconciliation reconciliation, ServiceJwtProperties properties) {
    this.reconciliation = reconciliation;
    this.interval = properties.keyReconcileInterval();
  }

  @Bean
  static ServiceKeyMetrics serviceKeyMetrics(MeterRegistry registry) {
    return new ServiceKeyMetrics(registry);
  }

  @Bean
  static ServiceKeyReconciliation serviceKeyReconciliation(
      ServiceKeyCache cache, ServiceKeyAliasSource aliases, ServiceKeyMetrics metrics) {
    return new ServiceKeyReconciliation(cache, aliases, metrics, Clock.systemUTC());
  }

  @Override
  public void configureTasks(ScheduledTaskRegistrar registrar) {
    registrar.addFixedDelayTask(new IntervalTask(reconciliation::reconcile, interval, interval));
  }
}
