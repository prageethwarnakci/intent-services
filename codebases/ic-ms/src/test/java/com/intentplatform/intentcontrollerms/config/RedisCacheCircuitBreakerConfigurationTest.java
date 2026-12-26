package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.common.circuitbreaker.configuration.CommonCircuitBreakerConfigurationProperties.InstanceProperties;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.serializer.SerializationException;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.2 (ic-ms, breaker configuration half):
 * the {@code ic-ms-redis-cache} circuit-breaker instance is declared in the service's application
 * configuration, not in Java source, with the governed RESIL-01 through RESIL-06 defaults from
 * {@code sdd/core/resilience/policy.md} section 2, counts only cache-backend failures, has no
 * health indicator and no retry.
 *
 * <p>Reads the real {@code src/main/resources/application.yml} (and {@code application-prod.yml})
 * rather than an isolated test context; values are bound through Resilience4j's own {@code
 * InstanceProperties} so a kebab-case or camelCase spelling resolves the way it does at runtime.
 * Mirrors id-ms {@code RedisCacheCircuitBreakerConfigurationTest}.
 */
class RedisCacheCircuitBreakerConfigurationTest {

  private static final String INSTANCE = "ic-ms-redis-cache";
  private static final String MAIN_APPLICATION_YAML = "src/main/resources/application.yml";
  private static final String PROD_APPLICATION_YAML = "src/main/resources/application-prod.yml";

  @Test
  @DisplayName("application.yml declares the ic-ms-redis-cache breaker instance")
  void declaresTheRedisCacheBreakerInstanceInApplicationYaml() throws IOException {
    ConfigurableEnvironment environment = yamlEnvironment(MAIN_APPLICATION_YAML);

    assertThat(
            Binder.get(environment)
                .bind(
                    "resilience4j.circuitbreaker.instances." + INSTANCE,
                    Bindable.of(InstanceProperties.class))
                .isBound())
        .as("resilience4j.circuitbreaker.instances.%s is declared in application.yml", INSTANCE)
        .isTrue();
  }

  @Test
  @DisplayName("ic-ms-redis-cache uses the governed RESIL-01 to RESIL-06 defaults")
  void appliesTheGovernedResil01ToResil06Defaults() throws IOException {
    InstanceProperties breaker = boundBreaker(yamlEnvironment(MAIN_APPLICATION_YAML));

    // RESIL-01: count-based sliding window of 20 calls
    assertThat(breaker.getSlidingWindowType())
        .isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
    assertThat(breaker.getSlidingWindowSize()).isEqualTo(20);
    // RESIL-02: minimum calls before evaluation
    assertThat(breaker.getMinimumNumberOfCalls()).isEqualTo(10);
    // RESIL-03: failure-rate threshold
    assertThat(breaker.getFailureRateThreshold()).isEqualTo(50f);
    // RESIL-04: slow-call duration and rate
    assertThat(breaker.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(2));
    assertThat(breaker.getSlowCallRateThreshold()).isEqualTo(50f);
    // RESIL-05: open-state wait
    assertThat(breaker.getWaitDurationInOpenState()).isEqualTo(Duration.ofSeconds(30));
    // RESIL-06: half-open permitted calls
    assertThat(breaker.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
  }

  @Test
  @DisplayName(
      "only cache-backend failures count; a serialisation defect is ignored; no health indicator")
  void recordsOnlyBackendFailuresIgnoresSerialisationDefectsAndHasNoHealthIndicator()
      throws IOException {
    InstanceProperties breaker = boundBreaker(yamlEnvironment(MAIN_APPLICATION_YAML));

    assertThat(breaker.getRecordExceptions())
        .as("exceptions that count as a failed call")
        .containsExactly(DataAccessException.class);
    assertThat(breaker.getIgnoreExceptions())
        .as("a codec/serialisation defect is a local fault: neither a failure nor a success")
        .containsExactly(SerializationException.class);
    assertThat(breaker.getRegisterHealthIndicator())
        .as("an open cache breaker must not make readiness fail")
        .isFalse();
  }

  @Test
  @DisplayName("no retry is configured for the Redis cache dependency")
  void appliesNoRetryToCacheCalls() throws IOException {
    ConfigurableEnvironment environment = yamlEnvironment(MAIN_APPLICATION_YAML);

    // Guard against a vacuous pass: the file must declare the breaker for "no retry" to mean
    // anything about it.
    assertThat(
            allPropertyNames(environment)
                .filter(name -> name.startsWith("resilience4j.circuitbreaker."))
                .anyMatch(name -> name.contains(INSTANCE)))
        .as("the breaker %s is declared, so its (absent) retry is meaningful", INSTANCE)
        .isTrue();

    List<String> retryKeysForTheCache =
        allPropertyNames(environment)
            .filter(name -> name.startsWith("resilience4j.retry."))
            .filter(name -> name.contains(INSTANCE))
            .toList();

    assertThat(retryKeysForTheCache)
        .as("no Resilience4j retry configuration is declared for %s", INSTANCE)
        .isEmpty();
  }

  @Test
  @DisplayName("the prod profile switches Redis on (ADR-019: production runs on Redis)")
  void prodProfileSwitchesRedisOn() throws IOException {
    ConfigurableEnvironment environment = yamlEnvironment(PROD_APPLICATION_YAML);

    assertThat(
            Binder.get(environment)
                .bind("intent.external.redis.enabled", Boolean.class)
                .orElse(false))
        .as("intent.external.redis.enabled in application-prod.yml")
        .isTrue();
  }

  private static InstanceProperties boundBreaker(ConfigurableEnvironment environment) {
    return Binder.get(environment)
        .bind(
            "resilience4j.circuitbreaker.instances." + INSTANCE,
            Bindable.of(InstanceProperties.class))
        .orElseThrow(
            () ->
                new AssertionError(
                    "application.yml declares no resilience4j.circuitbreaker.instances."
                        + INSTANCE
                        + " block"));
  }

  private static Stream<String> allPropertyNames(ConfigurableEnvironment environment) {
    return environment.getPropertySources().stream()
        .filter(EnumerablePropertySource.class::isInstance)
        .map(EnumerablePropertySource.class::cast)
        .flatMap(source -> Stream.of(source.getPropertyNames()));
  }

  private static ConfigurableEnvironment yamlEnvironment(String file) throws IOException {
    List<PropertySource<?>> propertySources =
        new YamlPropertySourceLoader().load("application", new FileSystemResource(file));
    ConfigurableEnvironment environment = new StandardEnvironment();
    propertySources.forEach(source -> environment.getPropertySources().addLast(source));
    return environment;
  }
}
