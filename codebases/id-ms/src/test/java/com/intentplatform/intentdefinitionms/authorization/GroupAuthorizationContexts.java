package com.intentplatform.intentdefinitionms.authorization;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * A small application context holding only the group rules wiring, for the start-up tests. A full
 * production-profile {@code @SpringBootTest} needs a TLS PostgreSQL and a Redis cluster, so the
 * production guards are exercised the way {@code ProdDatasourceUrlGuardTest} exercises its guard:
 * with an {@link ApplicationContextRunner}. The wiring under test is {@link
 * GroupAuthorizationConfiguration}; the only other bean is a meter registry, which the application
 * provides itself.
 */
final class GroupAuthorizationContexts {

  static final String RULES_PATH_PROPERTY = "intent.authorization.group.rules-path";

  // @TestConfiguration, not @Configuration: the application's component scan covers this package
  // on the test classpath, and Spring Boot excludes @TestConfiguration classes from it. Without
  // it this wiring would leak into every @SpringBootTest context.
  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(GroupAuthorizationProperties.class)
  @Import(GroupAuthorizationConfiguration.class)
  static class Wiring {

    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }
  }

  private GroupAuthorizationContexts() {}

  /** A runner for {@code profile} ({@code null} for none) with the given {@code key=value}s. */
  static ApplicationContextRunner runner(String profile, String... properties) {
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withUserConfiguration(Wiring.class)
            .withPropertyValues(properties);
    if (profile != null) {
      runner =
          runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile));
    }
    return runner;
  }

  /** A runner in the default profile whose rules path is {@code rulesFile}. */
  static ApplicationContextRunner runnerFor(Path rulesFile) {
    return runner(null, RULES_PATH_PROPERTY + "=" + rulesFile);
  }

  /** A runner that receives its settings the way the chart passes them: environment variables. */
  static ApplicationContextRunner runnerWithEnvironment(Map<String, Object> environment) {
    return new ApplicationContextRunner()
        .withUserConfiguration(Wiring.class)
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("testEnvironment", environment)));
  }

  /** The first throwable of {@code type} in the cause chain of {@code failure}, if any. */
  static <T extends Throwable> Optional<T> causeOfType(Throwable failure, Class<T> type) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return Optional.of(type.cast(cause));
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return Optional.empty();
  }
}
