package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * Production Redis security is enforced at start-up (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, review finding CR-001; ADR-019 rules 12, 15 and 16; specification
 * section 2.10): in the {@code prod} profile the service must refuse to start unless Redis is a
 * cluster with TLS and one user with a password. Each negative test leaves one setting unsafe and
 * every other setting valid, so a failure can only come from that setting.
 *
 * <p>The failure message must name the offending property ({@code
 * intent.external.redis.cluster-nodes}, {@code ssl-enabled}, {@code username} or {@code password})
 * and never contain the password value. The test does not depend on where the check lives.
 */
class ReadCacheProdRedisSecurityGuardTest {

  private static final String SECRET = "s3cr3t-value-that-must-not-leak";

  @Configuration
  @EnableConfigurationProperties({ExternalDependencyProperties.class, ReadCacheProperties.class})
  static class PropertiesConfiguration {}

  private static ApplicationContextRunner runner(String profile, String... overrides) {
    List<String> values =
        new ArrayList<>(
            List.of(
                "spring.profiles.active=" + profile,
                "intent.external.redis.enabled=true",
                "intent.external.redis.host=cache-a.example.test",
                "intent.external.redis.port=6379",
                "intent.external.redis.cluster-nodes=cache-a.example.test:6379,cache-b.example.test:6380",
                "intent.external.redis.ssl-enabled=true",
                "intent.external.redis.username=ic-ms-cache",
                "intent.external.redis.password=" + SECRET));
    for (String override : overrides) {
      values.removeIf(v -> v.startsWith(override.substring(0, override.indexOf('=') + 1)));
      values.add(override);
    }
    return new ApplicationContextRunner()
        .withUserConfiguration(PropertiesConfiguration.class, ReadCacheConfiguration.class)
        .withPropertyValues(values.toArray(String[]::new));
  }

  private static void assertRefusesToStart(ApplicationContextRunner runner, String property) {
    runner.run(
        context -> {
          assertThat(context).hasFailed();
          Throwable failure = context.getStartupFailure();
          assertThat(failure).hasStackTraceContaining(property);
          for (Throwable t = failure; t != null; t = t.getCause()) {
            assertThat(String.valueOf(t.getMessage())).doesNotContain(SECRET);
          }
        });
  }

  @Test
  @DisplayName("ADR-019 rule 16: prod refuses to start with empty cluster-nodes")
  void prodRejectsEmptyClusterNodes() {
    assertRefusesToStart(
        runner("prod", "intent.external.redis.cluster-nodes="),
        "intent.external.redis.cluster-nodes");
  }

  @Test
  @DisplayName("ADR-019 rule 16: prod refuses to start with only blank cluster-nodes")
  void prodRejectsBlankClusterNodes() {
    assertRefusesToStart(
        runner("prod", "intent.external.redis.cluster-nodes= , "),
        "intent.external.redis.cluster-nodes");
  }

  @Test
  @DisplayName("ADR-019 rule 15: prod refuses to start with ssl-enabled=false")
  void prodRejectsTlsSwitchedOff() {
    assertRefusesToStart(
        runner("prod", "intent.external.redis.ssl-enabled=false"),
        "intent.external.redis.ssl-enabled");
  }

  @Test
  @DisplayName("ADR-019 rule 12: prod refuses to start with a blank user name")
  void prodRejectsBlankUsername() {
    assertRefusesToStart(
        runner("prod", "intent.external.redis.username="), "intent.external.redis.username");
  }

  @Test
  @DisplayName("ADR-019 rule 12: prod refuses to start with a blank password")
  void prodRejectsBlankPassword() {
    assertRefusesToStart(
        runner("prod", "intent.external.redis.password="), "intent.external.redis.password");
  }

  @Test
  @DisplayName("ADR-019 rule 16: prod still starts with the full cluster, TLS and credentials")
  void prodStartsWithTheFullyPopulatedConfiguration() {
    runner("prod").run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName("ADR-019 rule 16: a non-prod profile still starts with no credentials or TLS")
  void nonProdStartsWithoutCredentials() {
    runner(
            "local",
            "intent.external.redis.cluster-nodes=",
            "intent.external.redis.ssl-enabled=false",
            "intent.external.redis.username=",
            "intent.external.redis.password=")
        .run(context -> assertThat(context).hasNotFailed());
  }
}
