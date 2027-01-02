package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Task 99: Redis is required whenever the 'prod' profile is active, since the shipped Helm chart
 * runs multiple replicas and the non-Redis fallback cache is per-instance and never expires.
 */
class ReadCacheConfigurationTest {

  private final ReadCacheConfiguration configuration = new ReadCacheConfiguration();
  private final ReadCacheProperties cacheProperties = new ReadCacheProperties(300, 60);

  @Test
  void failsStartupWhenTheMultiReplicaProfileIsActiveAndRedisIsDisabled() {
    ExternalDependencyProperties properties = propertiesWithRedis(false);
    Environment environment = mock(Environment.class);
    when(environment.matchesProfiles(ReadCacheConfiguration.MULTI_REPLICA_PROFILE))
        .thenReturn(true);

    assertThatThrownBy(
            () -> configuration.idMsCacheManager(properties, cacheProperties, environment))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("redis.enabled")
        .hasMessageContaining(ReadCacheConfiguration.MULTI_REPLICA_PROFILE);
  }

  @Test
  void buildsARedisBackedCacheWhenTheMultiReplicaProfileIsActiveAndRedisIsEnabled() {
    ExternalDependencyProperties properties = propertiesWithRedis(true);
    Environment environment = mock(Environment.class);
    when(environment.matchesProfiles(ReadCacheConfiguration.MULTI_REPLICA_PROFILE))
        .thenReturn(true);

    CacheManager cacheManager =
        configuration.idMsCacheManager(properties, cacheProperties, environment);

    assertThat(cacheManager).isInstanceOf(RedisCacheManager.class);
  }

  @Test
  void usesTheInMemoryCacheWhenTheMultiReplicaProfileIsNotActiveAndRedisIsDisabled() {
    ExternalDependencyProperties properties = propertiesWithRedis(false);
    Environment environment = mock(Environment.class);
    when(environment.matchesProfiles(ReadCacheConfiguration.MULTI_REPLICA_PROFILE))
        .thenReturn(false);

    CacheManager cacheManager =
        configuration.idMsCacheManager(properties, cacheProperties, environment);

    assertThat(cacheManager).isInstanceOf(ConcurrentMapCacheManager.class);
  }

  @Test
  void wiresANonBlockingScanBasedBatchStrategyIntoTheRedisCacheWriter() {
    ExternalDependencyProperties properties = propertiesWithRedis(true);
    Environment environment = mock(Environment.class);
    when(environment.matchesProfiles(ReadCacheConfiguration.MULTI_REPLICA_PROFILE))
        .thenReturn(true);

    CacheManager cacheManager =
        configuration.idMsCacheManager(properties, cacheProperties, environment);

    RedisCacheWriter cacheWriter =
        (RedisCacheWriter) ReflectionTestUtils.getField(cacheManager, "cacheWriter");
    Object batchStrategy = ReflectionTestUtils.getField(cacheWriter, "batchStrategy");

    // BatchStrategies$Scan / BatchStrategies$Keys are package-private, so the concrete
    // Spring Data Redis type can't be named directly from this package -- distinguish by
    // simple name instead. KEYS blocks the whole Redis keyspace on every cache clear; only
    // SCAN is safe for production use.
    assertThat(batchStrategy.getClass().getSimpleName()).isEqualTo("Scan");
  }

  @Test
  void buildsARedisConnectionFactoryWithGovernedConnectAndCommandTimeouts() {
    Duration connectTimeout = Duration.ofMillis(1234);
    Duration commandTimeout = Duration.ofMillis(5678);
    ExternalDependencyProperties.Redis redis =
        new ExternalDependencyProperties.Redis(
            true, "localhost", 6379, "intent", connectTimeout, commandTimeout);

    LettuceConnectionFactory connectionFactory = configuration.buildConnectionFactory(redis);

    assertThat(connectionFactory.getClientConfiguration().getCommandTimeout())
        .isEqualTo(commandTimeout);
    assertThat(connectionFactory.getClientConfiguration().getClientOptions()).isPresent();
    assertThat(
            connectionFactory
                .getClientConfiguration()
                .getClientOptions()
                .orElseThrow()
                .getSocketOptions()
                .getConnectTimeout())
        .isEqualTo(connectTimeout);
  }

  private ExternalDependencyProperties propertiesWithRedis(boolean enabled) {
    return new ExternalDependencyProperties(
        null,
        new ExternalDependencyProperties.Redis(enabled, "localhost", 6379, "intent", null, null),
        null,
        null);
  }
}
