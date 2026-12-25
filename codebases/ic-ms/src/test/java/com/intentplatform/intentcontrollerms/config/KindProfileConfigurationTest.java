package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * The {@code kind} profile is for the local kind cluster only (OpenSpec change {@code
 * cache-refresh-at-lifecycle}, review finding CR-001, as id-ms did): it reaches the in-mesh
 * PostgreSQL through {@code INTENT_DATASOURCE_URL} with no TLS parameter and a plain,
 * credential-free standalone Redis from the {@code INTENT_REDIS_*} settings, with both dependencies
 * enabled. It must not apply the {@code prod}-only guards. The profile file {@code
 * application-kind.yml} is loaded through Spring's config-data mechanism, so the test fails until
 * that file exists.
 */
class KindProfileConfigurationTest {

  private static final String PLAIN_URL =
      "jdbc:postgresql://postgres.intent.svc.cluster.local:5432/intent";

  @Configuration
  @EnableConfigurationProperties({ExternalDependencyProperties.class, ReadCacheProperties.class})
  static class PropertiesConfiguration {}

  private static ApplicationContextRunner runner(String profile, String... extra) {
    String[] base = {
      "spring.profiles.active=" + profile,
      "INTENT_DATASOURCE_URL=" + PLAIN_URL,
      "INTENT_DATASOURCE_USERNAME=intent",
      "INTENT_DATASOURCE_PASSWORD=intent",
      "INTENT_REDIS_HOST=redis.intent.svc.cluster.local",
      "INTENT_REDIS_PORT=6380"
    };
    String[] all = new String[base.length + extra.length];
    System.arraycopy(base, 0, all, 0, base.length);
    System.arraycopy(extra, 0, all, base.length, extra.length);
    return new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withUserConfiguration(PropertiesConfiguration.class, ReadCacheConfiguration.class)
        .withPropertyValues(all);
  }

  @Test
  @DisplayName("kind resolves the in-mesh PostgreSQL and plain standalone Redis, both enabled")
  void kindResolvesPlainPostgresAndRedis() {
    runner("kind")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              var env = context.getEnvironment();
              assertThat(env.getProperty("spring.datasource.url")).isEqualTo(PLAIN_URL);
              assertThat(env.getProperty("spring.datasource.url")).doesNotContain("h2", "ssl");
              assertThat(env.getProperty("intent.external.postgres.enabled")).isEqualTo("true");
              assertThat(env.getProperty("intent.external.kafka.enabled")).isEqualTo("true");
              assertThat(env.getProperty("intent.external.redis.enabled")).isEqualTo("true");
              assertThat(env.getProperty("intent.external.redis.host"))
                  .isEqualTo("redis.intent.svc.cluster.local");
              assertThat(env.getProperty("intent.external.redis.port")).isEqualTo("6380");
              assertThat(env.getProperty("intent.external.redis.ssl-enabled")).isEqualTo("false");
              assertThat(env.getProperty("intent.external.redis.cluster-nodes", "")).isBlank();
              assertThat(env.getProperty("intent.external.redis.username", "")).isBlank();
              assertThat(env.getProperty("intent.external.redis.password", "")).isBlank();
              assertThat(env.getProperty("spring.datasource.hikari.data-source-properties.sslmode"))
                  .isNull();
            });
  }

  @Test
  @DisplayName("kind does not trigger the prod-only Redis and datasource guards")
  void kindDoesNotApplyProdGuards() {
    runner("kind")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getEnvironment().getProperty("intent.external.redis.enabled"))
                  .isEqualTo("true");
              // The guard is imported by ReadCacheConfiguration (bean name = class name), so it
              // is looked up by name: the class does not exist yet.
              assertThat(context.getBeanDefinitionNames())
                  .noneMatch(name -> name.endsWith("ProdRedisSecurityGuard"));
            });
  }

  @Test
  @DisplayName("prod with the same plain Redis settings still refuses to start")
  void prodStillRefusesPlainRedis() {
    runner("prod", "intent.external.redis.enabled=true")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .hasStackTraceContaining("intent.external.redis.cluster-nodes");
            });
  }
}
