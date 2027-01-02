package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.common.circuitbreaker.configuration.CommonCircuitBreakerConfigurationProperties.InstanceProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * ID-AC-022 (configuration half): the {@code id-ms-redis-cache} circuit-breaker instance is
 * declared in the service's application configuration, not in Java source, with the governed
 * RESIL-01 through RESIL-06 defaults from {@code sdd/core/resilience/policy.md} §2; the RESIL-07
 * Redis timeouts are unchanged; and no retry is applied to cache calls.
 *
 * <p>Like {@code ObservabilityConfigurationTest}, this reads the real {@code
 * src/main/resources/application.yml} rather than an isolated test context. The values are bound
 * through Resilience4j's own {@code InstanceProperties} so a kebab-case or camelCase spelling in
 * the YAML resolves the same way it does at runtime, and {@code ${ENV:default}} placeholders
 * resolve to their governed defaults.
 */
class RedisCacheCircuitBreakerConfigurationTest {

  private static final String INSTANCE = "id-ms-redis-cache";
  private static final String MAIN_APPLICATION_YAML = "src/main/resources/application.yml";

  @Test
  @DisplayName("ID-AC-022: application.yml declares the id-ms-redis-cache breaker instance")
  void declaresTheRedisCacheBreakerInstanceInApplicationYaml() throws IOException {
    ConfigurableEnvironment environment = mainApplicationYamlEnvironment();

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
  @DisplayName("ID-AC-022: id-ms-redis-cache uses the governed RESIL-01 to RESIL-06 defaults")
  void appliesTheGovernedResil01ToResil06Defaults() throws IOException {
    InstanceProperties breaker = boundBreaker(mainApplicationYamlEnvironment());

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
      "ID-AC-022: only cache-backend failures count; a serialisation defect is ignored; no health"
          + " indicator")
  void recordsOnlyBackendFailuresIgnoresSerialisationDefectsAndHasNoHealthIndicator()
      throws IOException {
    InstanceProperties breaker = boundBreaker(mainApplicationYamlEnvironment());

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
  @DisplayName("ID-AC-022: RESIL-07 Redis connect (2s) and command (10s) timeouts are unchanged")
  void keepsTheResil07RedisTimeoutsUnchanged() throws IOException {
    ConfigurableEnvironment environment = mainApplicationYamlEnvironment();

    assertThat(
            Binder.get(environment)
                .bind("intent.external.redis.connect-timeout", Duration.class)
                .orElse(null))
        .isEqualTo(Duration.ofSeconds(2));
    assertThat(
            Binder.get(environment)
                .bind("intent.external.redis.command-timeout", Duration.class)
                .orElse(null))
        .isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  @DisplayName("ID-AC-022: no retry is configured for the Redis cache dependency")
  void appliesNoRetryToCacheCalls() throws IOException {
    ConfigurableEnvironment environment = mainApplicationYamlEnvironment();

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
  @DisplayName("ID-AC-022: breaker thresholds are not hard-coded in Java source")
  void doesNotHardCodeBreakerThresholdsInJavaSource() throws IOException {
    // The instance and its thresholds belong in application configuration (ADR-001). Building a
    // CircuitBreakerConfig with governed thresholds in Java would bypass that.
    List<String> governedBuilderCalls =
        List.of(
            "slidingWindowSize(",
            "minimumNumberOfCalls(",
            "failureRateThreshold(",
            "slowCallDurationThreshold(",
            "slowCallRateThreshold(",
            "waitDurationInOpenState(",
            "permittedNumberOfCallsInHalfOpenState(");

    try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
      List<String> offenders =
          sources
              .filter(path -> path.toString().endsWith(".java"))
              .filter(path -> containsAny(path, governedBuilderCalls))
              .map(Path::toString)
              .toList();

      assertThat(offenders)
          .as("main sources that build circuit-breaker thresholds in Java")
          .isEmpty();
    }
  }

  private static boolean containsAny(Path file, List<String> fragments) {
    try {
      String content = Files.readString(file);
      return fragments.stream().anyMatch(content::contains);
    } catch (IOException exception) {
      throw new IllegalStateException("Could not read " + file, exception);
    }
  }

  private static InstanceProperties boundBreaker(ConfigurableEnvironment environment) {
    return Binder.get(environment)
        .bind(
            "resilience4j.circuitbreaker.instances." + INSTANCE,
            Bindable.of(InstanceProperties.class))
        .orElseThrow(
            () ->
                new AssertionError(
                    "ID-AC-022: application.yml declares no resilience4j.circuitbreaker.instances."
                        + INSTANCE
                        + " block"));
  }

  private static Stream<String> allPropertyNames(ConfigurableEnvironment environment) {
    return environment.getPropertySources().stream()
        .filter(EnumerablePropertySource.class::isInstance)
        .map(EnumerablePropertySource.class::cast)
        .flatMap(source -> Stream.of(source.getPropertyNames()));
  }

  private static ConfigurableEnvironment mainApplicationYamlEnvironment() throws IOException {
    List<PropertySource<?>> propertySources =
        new YamlPropertySourceLoader()
            .load("application", new FileSystemResource(MAIN_APPLICATION_YAML));
    ConfigurableEnvironment environment = new StandardEnvironment();
    propertySources.forEach(source -> environment.getPropertySources().addLast(source));
    return environment;
  }
}
