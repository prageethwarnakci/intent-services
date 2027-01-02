package com.intentplatform.intentcontrollerms.config;

import com.intentplatform.intentcontrollerms.persistence.CacheEntryTimeToLive;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import org.springframework.data.redis.serializer.RedisSerializer;

/**
 * The read cache behind the GET routes (ADR-019): Redis, shared by every replica, with two caches
 * whose keys are {@code <namespace>:<cache name>::<request shape>}. The cache name is what keeps
 * ic-ms entries apart from the entries other services keep on the same Redis, and a clear scans
 * only under its own cache name, never the whole keyspace.
 */
@Configuration
@Import(ProdRedisSecurityGuard.class)
public class ReadCacheConfiguration implements DisposableBean {

  public static final String SINGLE_RESOURCE_CACHE = "ic-ms-single-resource";
  public static final String LIST_CACHE = "ic-ms-list";

  /**
   * Deployment profile that runs multiple replicas. Redis is required whenever it is active: the
   * in-memory fallback is per pod, so a write on one pod would never refresh another pod's cache.
   */
  static final String MULTI_REPLICA_PROFILE = "prod";

  /** Period of the cluster topology refresh; adaptive refresh triggers run alongside it. */
  private static final Duration TOPOLOGY_REFRESH_PERIOD = Duration.ofSeconds(60);

  private volatile LettuceConnectionFactory redisConnectionFactory;

  @Bean
  CacheManager icMsCacheManager(
      ExternalDependencyProperties externalDependencies,
      ReadCacheProperties cacheProperties,
      Environment environment) {
    Duration singleResourceTtl = Duration.ofSeconds(cacheProperties.singleResourceTtlSeconds());
    Duration listTtl = Duration.ofSeconds(cacheProperties.listTtlSeconds());
    if (!externalDependencies.redis().enabled()) {
      if (environment.matchesProfiles(MULTI_REPLICA_PROFILE)) {
        throw new IllegalStateException(
            "intent.external.redis.enabled must be true when the '"
                + MULTI_REPLICA_PROFILE
                + "' profile is active: this deployment runs multiple replicas, and the "
                + "non-Redis fallback cache is per-instance and not shared across instances, "
                + "which would silently serve stale reads after a write on a different pod.");
      }
      return new TtlConcurrentMapCacheManager(
          new String[] {SINGLE_RESOURCE_CACHE, LIST_CACHE},
          Map.of(SINGLE_RESOURCE_CACHE, singleResourceTtl, LIST_CACHE, listTtl));
    }

    LettuceConnectionFactory connectionFactory =
        buildConnectionFactory(externalDependencies.redis());
    this.redisConnectionFactory = connectionFactory;
    RedisCacheConfiguration defaults =
        RedisCacheConfiguration.defaultCacheConfig()
            .prefixCacheNameWith(externalDependencies.redis().namespace() + ":")
            // The cache holds JSON text only: a plain string pair means a stored value is never
            // turned into an object by Java deserialisation.
            .serializeValuesWith(SerializationPair.fromSerializer(RedisSerializer.string()))
            .disableCachingNullValues();
    // Immediate writes make put/evict/clear synchronous: by default Spring Data Redis fires them
    // asynchronously, so a Redis failure on a write or a removal would never reach the caller or
    // the ic-ms-redis-cache circuit breaker.
    RedisCacheWriter cacheWriter =
        RedisCacheWriter.create(
            connectionFactory,
            writer -> writer.batchStrategy(BatchStrategies.scan(100)).immediateWrites(true));
    return RedisCacheManager.builder(cacheWriter)
        .withInitialCacheConfigurations(
            Map.of(
                SINGLE_RESOURCE_CACHE,
                defaults.entryTtl(singleResourceTtl),
                LIST_CACHE,
                defaults.entryTtl(listTtl)))
        .build();
  }

  /**
   * Reads the time an entry has left from Redis ({@code PTTL}). Empty when Redis is not the cache
   * backend or the entry has no expiry, so the caller falls back to the full configured time. An
   * entry that is gone or at zero (it expired between the cache hit and this read) has no time
   * left: zero is returned, so the stale body is never advertised with a positive max-age.
   */
  @Bean
  CacheEntryTimeToLive cacheEntryTimeToLive(
      CacheManager icMsCacheManager, ExternalDependencyProperties externalDependencies) {
    String prefix = externalDependencies.redis().namespace() + ":";
    return (cacheName, key) -> {
      LettuceConnectionFactory factory = redisConnectionFactory;
      if (factory == null) {
        return OptionalLong.empty();
      }
      byte[] redisKey = (prefix + cacheName + "::" + key).getBytes(StandardCharsets.UTF_8);
      try (RedisConnection connection = factory.getConnection()) {
        Long millis = connection.keyCommands().pTtl(redisKey);
        if (millis == null || millis == -1) {
          return OptionalLong.empty();
        }
        return OptionalLong.of(Math.max(millis, 0));
      }
    };
  }

  LettuceConnectionFactory buildConnectionFactory(ExternalDependencyProperties.Redis redis) {
    SocketOptions socketOptions =
        SocketOptions.builder().connectTimeout(redis.connectTimeout()).build();
    LettuceClientConfiguration.LettuceClientConfigurationBuilder clientConfig =
        LettuceClientConfiguration.builder().commandTimeout(redis.commandTimeout());
    if (redis.sslEnabled()) {
      clientConfig.useSsl();
    }
    LettuceConnectionFactory connectionFactory;
    if (redis.clusterMode()) {
      // Periodic and adaptive topology refresh, as recommended for ElastiCache clusters.
      clientConfig.clientOptions(
          ClusterClientOptions.builder()
              .socketOptions(socketOptions)
              .topologyRefreshOptions(
                  ClusterTopologyRefreshOptions.builder()
                      .enablePeriodicRefresh(TOPOLOGY_REFRESH_PERIOD)
                      .enableAllAdaptiveRefreshTriggers()
                      .build())
              .build());
      List<String> nodes =
          Arrays.stream(redis.clusterNodes().split(","))
              .map(String::trim)
              .filter(node -> !node.isEmpty())
              .toList();
      RedisClusterConfiguration cluster = new RedisClusterConfiguration(nodes);
      if (hasText(redis.username())) {
        cluster.setUsername(redis.username());
      }
      if (hasText(redis.password())) {
        cluster.setPassword(RedisPassword.of(redis.password()));
      }
      connectionFactory = new LettuceConnectionFactory(cluster, clientConfig.build());
    } else {
      clientConfig.clientOptions(ClientOptions.builder().socketOptions(socketOptions).build());
      RedisStandaloneConfiguration standalone =
          new RedisStandaloneConfiguration(redis.host(), redis.port());
      if (hasText(redis.username())) {
        standalone.setUsername(redis.username());
      }
      if (hasText(redis.password())) {
        standalone.setPassword(RedisPassword.of(redis.password()));
      }
      connectionFactory = new LettuceConnectionFactory(standalone, clientConfig.build());
    }
    connectionFactory.afterPropertiesSet();
    return connectionFactory;
  }

  private static boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  @Override
  public void destroy() {
    LettuceConnectionFactory factory = redisConnectionFactory;
    if (factory != null) {
      factory.destroy();
    }
  }
}
