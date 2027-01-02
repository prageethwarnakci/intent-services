package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentcontrollerms.IntentControllerApplication;
import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.cache.CacheManager;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.2 (ic-ms): which read cache the
 * service starts with per profile and setting (ADR-019: production runs on Redis and never starts
 * without it; outside production the in-memory cache stands in; a Redis clear uses SCAN, never
 * KEYS). Mirrors id-ms {@code ReadCacheConfigurationTest}, but reaches the cache only through
 * Spring's {@link CacheManager} bean type so no class the cache move creates is named here.
 *
 * <p>Each test starts the real application with {@link SpringApplicationBuilder} and closes it in a
 * {@code finally}, so a test that expects a start-up failure but gets a running context (today's
 * behaviour) does not leak it.
 */
class ReadCacheStartupTest {

  private static final AtomicInteger DATABASES = new AtomicInteger();

  // The prod profile refuses to start without intent.authorization.group.rules-path (a deployed pod
  // always has the group rules file mounted), so the prod boot below is given a readable file of
  // its own: mode off, so nothing about the boot changes beyond the guard being satisfied.
  private static final Path PROD_RULES_FILE = createProdRulesFile();

  private static Path createProdRulesFile() {
    try {
      Path file = Files.createTempFile("read-cache-startup-group-rules-", ".yaml");
      file.toFile().deleteOnExit();
      return Files.writeString(file, "mode: \"off\"\nunconfiguredDefault: coarse-only\n");
    } catch (IOException e) {
      throw new IllegalStateException("cannot create the group rules file of the prod boot", e);
    }
  }

  /** Command-line arguments: highest precedence, so they beat {@code application-prod.yml}. */
  private static String[] arguments(String... extra) {
    List<String> all =
        new java.util.ArrayList<>(
            List.of(
                "--spring.datasource.url=jdbc:h2:mem:iccachestartup"
                    + DATABASES.incrementAndGet()
                    + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
                "--spring.datasource.driver-class-name=org.h2.Driver",
                "--spring.datasource.username=sa",
                "--spring.datasource.password=",
                "--spring.flyway.locations=classpath:db/migration",
                "--intent.id-ms.base-url=http://127.0.0.1:1",
                "--intent.external.kafka.enabled=false",
                "--server.port=0"));
    all.addAll(List.of(extra));
    return all.toArray(String[]::new);
  }

  private static SpringApplicationBuilder application() {
    return new SpringApplicationBuilder(IntentControllerApplication.class)
        .web(WebApplicationType.SERVLET)
        .logStartupInfo(false);
  }

  @Test
  @DisplayName("ADR-019: the prod profile with Redis switched off refuses to start")
  void prodWithRedisSwitchedOffRefusesToStart() {
    ConfigurableApplicationContext[] started = new ConfigurableApplicationContext[1];
    try {
      assertThatThrownBy(
              () ->
                  started[0] =
                      application()
                          .profiles("prod")
                          .run(
                              arguments(
                                  "--intent.external.redis.enabled=false",
                                  "--intent.authorization.group.rules-path=" + PROD_RULES_FILE)))
          .as("start-up with profile prod and intent.external.redis.enabled=false")
          .hasStackTraceContaining("intent.external.redis.enabled");
    } finally {
      if (started[0] != null) {
        started[0].close();
      }
    }
  }

  @Test
  @DisplayName("ADR-019: outside prod with Redis off, one in-memory cache holds both cache names")
  void outsideProdWithRedisOffUsesOneInMemoryCacheWithBothCacheNames() {
    try (ConfigurableApplicationContext context = application().run(arguments())) {
      List<CacheManager> managers =
          List.copyOf(context.getBeansOfType(CacheManager.class).values());

      assertThat(managers).as("CacheManager beans").hasSize(1);
      CacheManager manager = managers.get(0);
      assertThat(manager)
          .as("outside prod the cache is not Redis")
          .isNotInstanceOf(RedisCacheManager.class);
      assertThat(manager.getCache("ic-ms-single-resource")).as("single-resource cache").isNotNull();
      assertThat(manager.getCache("ic-ms-list")).as("list cache").isNotNull();
    }
  }

  @Test
  @DisplayName("ADR-019: with Redis on, the cache is Redis-backed and clears with SCAN")
  void withRedisOnTheCacheManagerIsRedisBackedAndClearsWithScan() {
    try (FakeRedisServer redis = FakeRedisServer.start();
        ConfigurableApplicationContext context =
            application()
                .run(
                    arguments(
                        "--intent.external.redis.enabled=true",
                        "--intent.external.redis.host=127.0.0.1",
                        "--intent.external.redis.port=" + redis.port(),
                        "--intent.external.redis.namespace=intent"))) {
      List<CacheManager> managers =
          List.copyOf(context.getBeansOfType(CacheManager.class).values());

      assertThat(managers).as("CacheManager beans").hasSize(1);
      assertThat(managers.get(0)).as("cache manager").isInstanceOf(RedisCacheManager.class);
      Object cacheWriter = ReflectionTestUtils.getField(managers.get(0), "cacheWriter");
      assertThat(
              ReflectionTestUtils.getField(cacheWriter, "batchStrategy").getClass().getSimpleName())
          .as("cache clear strategy (SCAN, never KEYS)")
          .isEqualTo("Scan");
    }
  }
}
