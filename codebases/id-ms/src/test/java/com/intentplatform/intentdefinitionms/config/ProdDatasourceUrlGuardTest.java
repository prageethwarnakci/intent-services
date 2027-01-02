package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * Production datasource URL guard (OpenSpec change {@code cache-refresh-at-lifecycle}; ADR-020;
 * specification section 3.12, Redis per environment): the JDBC URL comes from a Secret, and a TLS
 * parameter inside the URL wins over the profile's Hikari property, so in the prod profile the
 * service must refuse to start when the URL carries {@code sslmode}, {@code sslrootcert}, {@code
 * ssl} or {@code sslfactory}.
 *
 * <p>Expected production hook: class {@code
 * com.intentplatform.intentdefinitionms.config.ProdDatasourceUrlGuard}, a {@code @Profile("prod")}
 * {@code @Configuration} that validates {@code spring.datasource.url} at start-up. The test finds
 * it by class name, so it needs no other wiring.
 */
class ProdDatasourceUrlGuardTest {

  private static final String CLEAN_URL = "jdbc:postgresql://db.internal:5432/idms?user=idms";

  @Configuration(proxyBeanMethods = false)
  @ComponentScan(
      basePackages = "com.intentplatform.intentdefinitionms.config",
      useDefaultFilters = false,
      includeFilters =
          @ComponentScan.Filter(type = FilterType.REGEX, pattern = ".*\\.ProdDatasourceUrlGuard"))
  static class GuardOnly {}

  private ApplicationContextRunner runner(String profile, String url) {
    return new ApplicationContextRunner()
        .withUserConfiguration(GuardOnly.class)
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
        .withPropertyValues(
            "spring.datasource.url=" + url,
            "intent.external.redis.enabled=true",
            "INTENT_DATASOURCE_SSL_ROOT_CERT=/etc/ssl/db-ca.pem");
  }

  @Test
  @DisplayName("ADR-020: prod refuses to start when the URL carries sslmode=disable")
  void prodRejectsSslmodeInTheUrl() {
    runner("prod", CLEAN_URL + "&sslmode=disable")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining("sslmode");
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"sslrootcert=/x", "ssl=false", "sslfactory=org.example.Trusting"})
  @DisplayName("ADR-020: prod refuses to start when the URL carries any other TLS parameter")
  void prodRejectsOtherTlsParametersInTheUrl(String parameter) {
    String name = parameter.substring(0, parameter.indexOf('='));

    runner("prod", CLEAN_URL + "&" + parameter)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure()).hasStackTraceContaining(name);
            });
  }

  @Test
  @DisplayName("ADR-020: prod starts when the URL carries none of the TLS parameters")
  void prodStartsWithACleanUrl() {
    runner("prod", CLEAN_URL).run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName("ADR-020: the local profile is unchanged and starts with sslmode=disable")
  void localProfileAllowsSslmodeInTheUrl() {
    runner("local", "jdbc:postgresql://localhost/idms?sslmode=disable")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName("ADR-020: the failure message names the parameter and never the URL's password")
  void failureMessageDoesNotLeakTheUrlCredentials() {
    runner("prod", "jdbc:postgresql://idms:secret@db.internal/idms?password=secret&sslmode=disable")
        .run(
            context -> {
              assertThat(context).hasFailed();
              Throwable failure = context.getStartupFailure();
              assertThat(failure).hasStackTraceContaining("sslmode");
              for (Throwable t = failure; t != null; t = t.getCause()) {
                assertThat(String.valueOf(t.getMessage())).doesNotContain("secret");
              }
            });
  }
}
