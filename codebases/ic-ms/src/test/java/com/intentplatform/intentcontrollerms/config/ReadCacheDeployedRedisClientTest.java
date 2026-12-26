package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisNode;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The Redis client of the deployed profiles (OpenSpec change {@code cache-refresh-at-lifecycle},
 * task 2.5 (the Redis security part, pulled forward on review finding CR-001); ADR-019 rule 16,
 * ADR-020): in {@code prod} a cluster-mode client with TLS, and the configured user name and
 * password; a local run keeps the single-node connection. No Redis is contacted: only the
 * connection factory the cache manager is built with is inspected.
 *
 * <p>Property names the service is expected to bind, under the existing {@code
 * intent.external.redis} prefix (the service does not use {@code spring.data.redis.*}, so the
 * settings live on {@code ExternalDependencyProperties.Redis}): {@code cluster-nodes}
 * (comma-separated host:port list; empty means single node), {@code ssl-enabled} (boolean), {@code
 * username}, {@code password}. The existing six-argument {@code Redis} constructor stays usable by
 * the current tests.
 */
class ReadCacheDeployedRedisClientTest {

  @Configuration
  @EnableConfigurationProperties({ExternalDependencyProperties.class, ReadCacheProperties.class})
  static class PropertiesConfiguration {}

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(PropertiesConfiguration.class, ReadCacheConfiguration.class);

  @Test
  @DisplayName("ADR-019 rule 16: prod builds a cluster-mode TLS client with the configured user")
  void prodBuildsAClusterModeTlsClientWithTheConfiguredUserNameAndPassword() {
    runner
        .withPropertyValues(
            "spring.profiles.active=prod",
            "intent.external.redis.enabled=true",
            "intent.external.redis.host=cache-a.example.test",
            "intent.external.redis.port=6379",
            "intent.external.redis.cluster-nodes=cache-a.example.test:6379,cache-b.example.test:6380",
            "intent.external.redis.ssl-enabled=true",
            "intent.external.redis.username=ic-ms-cache",
            "intent.external.redis.password=not-a-real-password")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              LettuceConnectionFactory factory = connectionFactory(context);
              assertThat(factory.isClusterAware()).as("cluster mode").isTrue();
              assertThat(factory.getClientConfiguration().isUseSsl()).as("TLS").isTrue();
              assertThat(factory.getClusterConfiguration().getUsername())
                  .as("user name")
                  .isEqualTo("ic-ms-cache");
              assertThat(
                      factory.getClusterConfiguration().getPassword().toOptional().map(String::new))
                  .as("password")
                  .contains("not-a-real-password");
              assertThat(factory.getClusterConfiguration().getClusterNodes())
                  .as("cluster nodes")
                  .extracting((RedisNode node) -> node.getHost() + ":" + node.getPort())
                  .containsExactlyInAnyOrder(
                      "cache-a.example.test:6379", "cache-b.example.test:6380");
              assertThat(batchStrategyName(context))
                  .as("cache clear strategy in cluster mode (SCAN, never KEYS)")
                  .isEqualTo("Scan");
            });
  }

  @Test
  @DisplayName("ADR-019 rule 16: a local run keeps the single-node, non-TLS connection")
  void aLocalRunKeepsTheSingleNodeConnection() {
    runner
        .withPropertyValues(
            "spring.profiles.active=local",
            "intent.external.redis.enabled=true",
            "intent.external.redis.host=127.0.0.1",
            "intent.external.redis.port=6390")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              LettuceConnectionFactory factory = connectionFactory(context);
              assertThat(factory.isClusterAware()).as("cluster mode").isFalse();
              assertThat(factory.getClientConfiguration().isUseSsl()).as("TLS").isFalse();
              assertThat(factory.getHostName()).isEqualTo("127.0.0.1");
              assertThat(factory.getPort()).isEqualTo(6390);
            });
  }

  @Test
  @DisplayName("ADR-019 rule 16: prod with Redis switched off still refuses to start")
  void prodWithRedisSwitchedOffStillRefusesToStart() {
    runner
        .withPropertyValues("spring.profiles.active=prod", "intent.external.redis.enabled=false")
        .run(
            context ->
                assertThat(context)
                    .hasFailed()
                    .getFailure()
                    .hasStackTraceContaining("intent.external.redis.enabled must be true"));
  }

  private static LettuceConnectionFactory connectionFactory(AssertableApplicationContext context) {
    Object cacheWriter = ReflectionTestUtils.getField(cacheManager(context), "cacheWriter");
    return (LettuceConnectionFactory)
        ReflectionTestUtils.getField(cacheWriter, "connectionFactory");
  }

  private static String batchStrategyName(AssertableApplicationContext context) {
    Object cacheWriter = ReflectionTestUtils.getField(cacheManager(context), "cacheWriter");
    return ReflectionTestUtils.getField(cacheWriter, "batchStrategy").getClass().getSimpleName();
  }

  private static CacheManager cacheManager(AssertableApplicationContext context) {
    List<CacheManager> managers = List.copyOf(context.getBeansOfType(CacheManager.class).values());
    assertThat(managers).hasSize(1);
    return managers.get(0);
  }
}
