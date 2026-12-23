package com.intentplatform.intentcontrollerms.config;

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
 * Production datasource URL guard (OpenSpec change {@code cache-refresh-at-lifecycle}, task 2.4;
 * ADR-020; specification 2.10, Redis and PostgreSQL per environment): the JDBC URL comes from a
 * Secret, and a TLS parameter inside the URL wins over the profile's Hikari property, so in the
 * prod profile the service must refuse to start when the URL carries {@code sslmode}, {@code
 * sslrootcert}, {@code ssl} or {@code sslfactory}. A port of the id-ms test.
 *
 * <p>Expected production hook: class {@code
 * com.intentplatform.intentcontrollerms.config.ProdDatasourceUrlGuard}, a {@code @Profile("prod")}
 * {@code @Configuration} that validates {@code spring.datasource.url} at start-up. The test finds
 * it by class name, so it needs no other wiring and compiles before the class exists. The tests
 * that pass today because no guard exists yet are labelled "guard (passes today)".
 */
class ProdDatasourceUrlGuardTest {

  private static final String CLEAN_URL = "jdbc:postgresql://db.internal:5432/icms?user=icms";

  @Configuration(proxyBeanMethods = false)
  @ComponentScan(
      basePackages = "com.intentplatform.intentcontrollerms.config",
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
  @DisplayName("guard (passes today): prod starts when the URL carries none of the TLS parameters")
  void prodStartsWithACleanUrl() {
    runner("prod", CLEAN_URL).run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName(
      "guard (passes today): the local profile is unchanged and starts with sslmode=disable")
  void localProfileAllowsSslmodeInTheUrl() {
    runner("local", "jdbc:postgresql://localhost/icms?sslmode=disable")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName("ADR-020: the failure message names the parameter and never the URL's password")
  void failureMessageDoesNotLeakTheUrlCredentials() {
    runner("prod", "jdbc:postgresql://icms:secret@db.internal/icms?password=secret&sslmode=disable")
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
