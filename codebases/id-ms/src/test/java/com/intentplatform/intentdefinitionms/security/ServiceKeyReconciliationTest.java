package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeServiceKeyAliasSource;
import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Reconciliation of the service key cache with the three signing aliases (ID-AC-042 clauses a, i, k
 * and l; ID MS Specification section 3.15, Service JWT). The job is driven by calling {@link
 * ServiceKeyReconciliation#reconcile()} and by a clock the test moves.
 */
class ServiceKeyReconciliationTest {

  private static final String GREEN = "alias/ime-kms-green-key";
  private static final String BLUE = "alias/ime-kms-blue-key";
  private static final String PURPLE = "alias/ime-kms-purple-key";

  private static final String KID_GREEN = ServiceEs256Tokens.KID_GREEN;
  private static final String KID_BLUE = ServiceEs256Tokens.KID_BLUE;
  private static final String KID_PURPLE = "mrk-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String KID_OLD = "mrk-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

  private static final String LAST_SUCCESS =
      "id_ms_service_jwt_key_reconciliation_last_success_seconds";
  private static final String FAILURES = "id_ms_service_jwt_key_lookup_failure_count";

  private final KeyPair pair = ServiceEs256Tokens.newKeyPair();
  private FakeServicePublicKeySource source;
  private FakeServiceKeyAliasSource aliases;
  private ServiceKeyCache cache;
  private MeterRegistry registry;
  private Instant now;
  private ServiceKeyReconciliation reconciliation;

  @BeforeEach
  void setUp() {
    source = new FakeServicePublicKeySource();
    for (String kid : new String[] {KID_GREEN, KID_BLUE, KID_PURPLE, KID_OLD}) {
      source.key(kid, pair.getPublic());
    }
    aliases =
        new FakeServiceKeyAliasSource()
            .keyIdBehind(GREEN, KID_GREEN)
            .keyIdBehind(BLUE, KID_BLUE)
            .keyIdBehind(PURPLE, KID_PURPLE);
    cache = new ServiceKeyCache(source);
    registry = new SimpleMeterRegistry();
    now = Instant.parse("2027-01-02T10:00:00Z");
    reconciliation =
        new ServiceKeyReconciliation(
            cache,
            aliases,
            new ServiceKeyMetrics(registry),
            new Clock() {
              @Override
              public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
              }

              @Override
              public Clock withZone(java.time.ZoneId zone) {
                return this;
              }

              @Override
              public Instant instant() {
                return now;
              }
            });
    for (String kid : new String[] {KID_GREEN, KID_BLUE, KID_PURPLE, KID_OLD}) {
      cache.keyFor(kid);
    }
  }

  private double lastSuccess() {
    return registry.get(LAST_SUCCESS).gauge().value();
  }

  private double failures() {
    return registry.get(FAILURES).counter().count();
  }

  @Test
  @DisplayName("Reconciliation: a key under none of the aliases is evicted after a complete run")
  void aKeyUnderNoAliasIsEvictedAfterACompleteReconciliation() {
    assertThat(reconciliation.reconcile()).isTrue();

    assertThat(cache.cachedKeyIds()).doesNotContain(KID_OLD);
    // the evicted key is refused on its next use, with no lookup, though the source still has it
    // (ID-AC-042: a token signed with it is 401 after the next reconciliation)
    assertThat(cache.keyFor(KID_OLD)).isEmpty();
    assertThat(source.callsFor(KID_OLD)).isEqualTo(1);
    assertThat(cache.cachedKeyIds()).doesNotContain(KID_OLD);
  }

  @Test
  @DisplayName("Reconciliation: no key is evicted when an alias read fails")
  void noKeyIsEvictedWhenAnAliasReadFails() {
    aliases.failRead(BLUE, "InternalFailure");

    assertThat(reconciliation.reconcile()).isFalse();

    assertThat(cache.cachedKeyIds())
        .containsExactlyInAnyOrder(KID_GREEN, KID_BLUE, KID_PURPLE, KID_OLD);
  }

  @Test
  @DisplayName("Reconciliation: no key is evicted when an alias read is throttled")
  void noKeyIsEvictedWhenAnAliasReadIsThrottled() {
    aliases.failRead(PURPLE, "ThrottlingException");

    assertThat(reconciliation.reconcile()).isFalse();

    assertThat(cache.cachedKeyIds()).contains(KID_OLD);
    // and the next interval retries, and evicts once the reads succeed
    aliases.keyIdBehind(PURPLE, KID_PURPLE);
    assertThat(reconciliation.reconcile()).isTrue();
    assertThat(cache.cachedKeyIds()).doesNotContain(KID_OLD);
  }

  @Test
  @DisplayName("Reconciliation: a key under the blue alias is retained")
  void aKeyUnderTheBlueAliasIsRetained() {
    reconciliation.reconcile();

    assertThat(cache.cachedKeyIds()).contains(KID_BLUE);
  }

  @Test
  @DisplayName("Reconciliation: a key under the purple alias is retained")
  void aKeyUnderThePurpleAliasIsRetained() {
    reconciliation.reconcile();

    assertThat(cache.cachedKeyIds()).contains(KID_PURPLE, KID_GREEN);
  }

  @Test
  @DisplayName("Reconciliation: the interval is five minutes by default")
  void theDefaultIntervalIsFiveMinutes() {
    assertThat(new ServiceJwtProperties(null).keyReconcileInterval())
        .isEqualTo(Duration.ofMinutes(5));
    new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues("spring.config.location=file:src/main/resources/")
        .withUserConfiguration(PropertiesOnly.class)
        .run(
            context ->
                assertThat(context.getBean(ServiceJwtProperties.class).keyReconcileInterval())
                    .isEqualTo(Duration.ofMinutes(5)));
  }

  @Test
  @DisplayName("Reconciliation: the interval setting is read and drives the scheduled task")
  void theIntervalSettingIsRead() {
    new ApplicationContextRunner()
        .withPropertyValues("intent.security.service-jwt.key-reconcile-interval=2m")
        .withUserConfiguration(PropertiesOnly.class)
        .run(
            context -> {
              ServiceJwtProperties properties = context.getBean(ServiceJwtProperties.class);
              assertThat(properties.keyReconcileInterval()).isEqualTo(Duration.ofMinutes(2));
              ScheduledTaskRegistrar registrar = new ScheduledTaskRegistrar();
              new ServiceKeyReconciliationConfiguration(reconciliation, properties)
                  .configureTasks(registrar);
              assertThat(registrar.getFixedDelayTaskList()).hasSize(1);
              var task = registrar.getFixedDelayTaskList().get(0);
              assertThat(task.getIntervalDuration()).isEqualTo(Duration.ofMinutes(2));
              assertThat(task.getInitialDelayDuration()).isEqualTo(Duration.ofMinutes(2));
            });
  }

  @Test
  @DisplayName("Reconciliation: a non-positive or unparsable interval stops start-up by name")
  void aNonPositiveIntervalFailsStartUp() {
    for (String value : new String[] {"0s", "-5m", "soon"}) {
      new ApplicationContextRunner()
          .withPropertyValues("intent.security.service-jwt.key-reconcile-interval=" + value)
          .withUserConfiguration(PropertiesOnly.class)
          .run(
              context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("key-reconcile-interval");
              });
    }
  }

  @Test
  @DisplayName("Reconciliation: the failure counter counts each failed or throttled alias read")
  void theFailureCounterCountsAFailedRead() {
    assertThat(failures()).isZero();
    reconciliation.reconcile();
    assertThat(failures()).isZero();

    aliases.failRead(GREEN, "InternalFailure");
    aliases.failRead(BLUE, "ThrottlingException");
    reconciliation.reconcile();

    assertThat(failures()).isEqualTo(2.0);
  }

  @Test
  @DisplayName("Reconciliation: the last-success gauge moves only on a complete run")
  void theLastSuccessGaugeMovesOnlyOnACompleteReconciliation() {
    assertThat(lastSuccess()).isZero();

    reconciliation.reconcile();
    double first = lastSuccess();
    assertThat(first).isEqualTo(now.getEpochSecond());

    now = now.plusSeconds(300);
    aliases.failRead(BLUE, "InternalFailure");
    reconciliation.reconcile();
    assertThat(lastSuccess()).isEqualTo(first);

    aliases.keyIdBehind(BLUE, KID_BLUE);
    reconciliation.reconcile();
    assertThat(lastSuccess()).isEqualTo(now.getEpochSecond());
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(ServiceJwtProperties.class)
  static class PropertiesOnly {}
}
