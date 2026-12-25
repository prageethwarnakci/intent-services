package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;

/**
 * A rules path made only of whitespace really reaches the code untrimmed and is treated as no path
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, task 2.17; capability {@code
 * id-ms-group-authorization-status}, scenario "No rules file"; phase 1, "An absent rules path
 * follows the profile").
 *
 * <p>{@code TestPropertyValues}, which the other start-up tests use, trims its values, so a path of
 * spaces never reached the code there. Here the value is put in a {@code MapPropertySource}, which
 * is not trimmed, and the tests first prove that the bound property still holds the spaces, then
 * show the outcome: outside production the rules are not loaded and the mode is {@code off}; in
 * production the pod refuses to start, naming the property.
 */
class GroupRulesWhitespacePathTest {

  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(GroupAuthorizationProperties.class)
  @Import(GroupAuthorizationConfiguration.class)
  static class Wiring {

    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }
  }

  private static ApplicationContextRunner runnerWithUntrimmedPath(String path, String profile) {
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withUserConfiguration(Wiring.class)
            .withInitializer(
                context ->
                    context
                        .getEnvironment()
                        .getPropertySources()
                        .addFirst(
                            new MapPropertySource(
                                "untrimmed", Map.<String, Object>of(RULES_PATH_PROPERTY, path))));
    if (profile != null) {
      runner =
          runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile));
    }
    return runner;
  }

  @ParameterizedTest(name = "path of {0} characters")
  @ValueSource(ints = {1, 3, 12})
  @DisplayName("Whitespace path: the spaces reach the bound properties untrimmed")
  void theSpacesReachTheBoundPropertiesUntrimmed(int length) {
    String spaces = " ".repeat(length);

    runnerWithUntrimmedPath(spaces, null)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getEnvironment().getProperty(RULES_PATH_PROPERTY))
                  .as("the environment value")
                  .isEqualTo(spaces);
              assertThat(context.getBean(GroupAuthorizationProperties.class).rulesPath())
                  .as("the value the wiring is given")
                  .isEqualTo(spaces);
            });
  }

  @ParameterizedTest(name = "path of {0} characters")
  @ValueSource(ints = {1, 3, 12})
  @DisplayName("Whitespace path: it is no path, so the rules are not loaded and the mode is off")
  void itIsNoPath(int length) {
    runnerWithUntrimmedPath(" ".repeat(length), null)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupAuthorizationStatus status = context.getBean(GroupAuthorizationStatus.class);
              assertThat(status.rulesLoaded()).isFalse();
              assertThat(status.mode()).isEqualTo(Mode.OFF);
              assertThat(context.getBean(GroupPolicy.class).mode()).isEqualTo(Mode.OFF);
            });
  }

  @Test
  @DisplayName("Whitespace path: handed straight to the wiring it is also no path")
  void handedStraightToTheWiringItIsAlsoNoPath() {
    GroupAuthorizationProperties properties = new GroupAuthorizationProperties("   ");
    GroupAuthorizationConfiguration wiring = new GroupAuthorizationConfiguration();

    GroupPolicy policy = wiring.groupPolicy(properties);
    GroupAuthorizationStatus status = wiring.groupAuthorizationStatus(properties, policy);

    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(status.rulesLoaded()).isFalse();
  }

  @Test
  @DisplayName("Whitespace path: in production it refuses to start, naming the property")
  void inProductionItRefusesToStart() {
    runnerWithUntrimmedPath("   ", "prod")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }

  @Test
  @DisplayName("Whitespace path: a path with real text around spaces is a path, not no path")
  void aPathWithTextIsAPath() {
    runnerWithUntrimmedPath("  /no/such/dir/rules.yaml ", null)
        .run(
            context -> {
              // The negative of the cases above: this is a path, and it does not exist.
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(RULES_PATH_PROPERTY);
            });
  }
}
