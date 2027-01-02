package com.intentplatform.intentcontrollerms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Contract check for {@link FakeRedisServer}, the test double the ID-AC-022 breaker tests rely on.
 * Per {@code sdd/core/testing/mocking-policy.md} a mock must match the real contract shape, so this
 * drives the real Lettuce + Spring Data Redis {@link RedisCacheManager} (configured the way {@code
 * ReadCacheConfiguration} configures it: same key prefix, {@code BatchStrategies.scan(100)} clear)
 * against the fake and proves the fake behaves like a Redis for the command shapes the cache emits,
 * and that each failure mode surfaces as a Spring {@link DataAccessException}. It exercises no
 * production breaker behaviour; it exists so a red breaker test can only mean the breaker is
 * missing, not that the double is broken.
 */
class FakeRedisServerContractTest {

  private static final String CACHE = "ic-ms-single-resource";
  private static final String OTHER_CACHE = "ic-ms-list";

  private static FakeRedisServer redis;
  private static LettuceConnectionFactory connectionFactory;
  private static RedisCacheManager cacheManager;

  @BeforeAll
  static void startServerAndRealCacheStack() {
    redis = FakeRedisServer.start();
    connectionFactory =
        new LettuceConnectionFactory(
            new RedisStandaloneConfiguration("127.0.0.1", redis.port()),
            LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(200)).build());
    connectionFactory.afterPropertiesSet();
    RedisCacheConfiguration defaults =
        RedisCacheConfiguration.defaultCacheConfig()
            .prefixCacheNameWith("intent:")
            .disableCachingNullValues()
            .entryTtl(Duration.ofSeconds(60));
    cacheManager =
        RedisCacheManager.builder(
                RedisCacheWriter.nonLockingRedisCacheWriter(
                    connectionFactory, BatchStrategies.scan(100)))
            .withCacheConfiguration(CACHE, defaults)
            .withCacheConfiguration(OTHER_CACHE, defaults)
            .build();
    cacheManager.afterPropertiesSet();
  }

  @AfterAll
  static void stopServer() {
    connectionFactory.destroy();
    redis.close();
  }

  @BeforeEach
  @AfterEach
  void resetServer() {
    redis.reset();
  }

  @Test
  void servesPutGetEvictAndPerCacheClearLikeARealRedis() {
    Cache cache = cacheManager.getCache(CACHE);
    Cache other = cacheManager.getCache(OTHER_CACHE);

    // Spring Data Redis 4.x writes (put), evict and clear() fire-and-forget by default: the call
    // returns before the command reaches the server, so each write is awaited here.
    cache.put("k1", "v1");
    cache.put("k2", "v2");
    other.put("k1", "other");
    awaitKeyCount(3);
    assertThat(cache.get("k1", String.class)).isEqualTo("v1");
    assertThat(cache.get("missing")).isNull();

    cache.evict("k1");
    awaitKeyCount(2);
    assertThat(cache.get("k1")).isNull();

    cache.clear();
    awaitKeyCount(1);
    assertThat(cache.get("k2")).isNull();
    assertThat(other.get("k1", String.class)).isEqualTo("other");
    assertThat(redis.clearCountFor(CACHE)).isEqualTo(1);
    assertThat(redis.clearCountFor(OTHER_CACHE)).isZero();
  }

  @Test
  void invalidateIsTheSynchronousCounterpartOfClear() {
    Cache cache = cacheManager.getCache(CACHE);
    cache.put("k1", "v1");
    awaitKeyCount(1);

    assertThat(cache.invalidate()).isTrue();

    // No waiting: unlike clear(), invalidate() has completed on the server when it returns.
    assertThat(redis.keyCount()).isZero();
    assertThat(redis.clearCountFor(CACHE)).isEqualTo(1);
  }

  @Test
  void keepsTheTimeToLiveOfAnEntryAndAgesItWithTheFakeClock() {
    Cache cache = cacheManager.getCache(CACHE);
    cache.put("ttl", "v");
    awaitKeyCount(1);
    byte[] key =
        "intent:ic-ms-single-resource::ttl".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    long fresh = pttl(key);
    redis.advanceClock(Duration.ofSeconds(50));
    long aged = pttl(key);

    assertThat(fresh).as("PTTL of a new entry (60s configured)").isBetween(59_000L, 60_000L);
    assertThat(aged).as("PTTL after the fake clock moved 50s").isBetween(9_000L, 10_000L);
    redis.advanceClock(Duration.ofSeconds(11));
    assertThat(cache.get("ttl")).as("entry past its time to live").isNull();
    assertThat(pttl(key)).as("PTTL of an absent key").isEqualTo(-2L);
  }

  private static long pttl(byte[] key) {
    try (var connection = connectionFactory.getConnection()) {
      return connection.keyCommands().pTtl(key);
    }
  }

  @Test
  void countsDataCommandsButNotHandshakeTraffic() {
    Cache cache = cacheManager.getCache(CACHE);
    int before = redis.dataCommandCount();

    cache.get("absent");

    assertThat(redis.dataCommandCount() - before).isEqualTo(1);
    assertThat(redis.commandCount("GET")).isGreaterThanOrEqualTo(1);
  }

  @Test
  void serverErrorModeSurfacesAsADataAccessException() {
    redis.setMode(FakeRedisServer.Mode.SERVER_ERROR);

    assertThatThrownBy(() -> cacheManager.getCache(CACHE).get("k"))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void stallModeSurfacesAsACommandTimeoutAndLaterServesNormally() {
    Cache cache = cacheManager.getCache(CACHE);
    cache.put("k", "v");
    redis.setMode(FakeRedisServer.Mode.STALL);

    assertThatThrownBy(() -> cache.get("k")).isInstanceOf(DataAccessException.class);

    redis.reset();
    assertThat(cache.get("k")).isNull();
  }

  @Test
  void clearErrorModeFailsOnlyTheClearCommands() {
    Cache cache = cacheManager.getCache(CACHE);
    redis.setMode(FakeRedisServer.Mode.CLEAR_ERROR);

    cache.put("k", "v");
    awaitKeyCount(1);
    assertThat(cache.get("k", String.class)).isEqualTo("v");
    // The synchronous clear surfaces the server error...
    assertThatThrownBy(cache::invalidate).isInstanceOf(DataAccessException.class);
    // ...while the default fire-and-forget clear() returns normally and the entry survives.
    cache.clear();
    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> redis.clearCountFor(CACHE) >= 2);
    assertThat(redis.keyCount()).isEqualTo(1);
  }

  @Test
  void dataCommandHookSeesEachDataCommandInOrderAndIsRemovedByReset() {
    Cache cache = cacheManager.getCache(CACHE);
    java.util.List<String> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    redis.onDataCommand(seen::add);

    cache.put("hook", "v");
    awaitKeyCount(1);
    cache.get("hook", String.class);
    cache.invalidate();

    assertThat(seen)
        .as("one entry per data command, in arrival order, no handshake traffic")
        .isEqualTo(redis.dataCommandNames())
        .hasSizeGreaterThanOrEqualTo(3);
    assertThat(seen.get(seen.size() - 1)).as("the clear ends with a removal").isNotEqualTo("GET");
    redis.reset();
    int before = seen.size();
    cache.get("hook");
    assertThat(seen).as("reset removes the hook").hasSize(before);
  }

  @Test
  void aThrowingDataCommandHookDoesNotBreakTheConnection() {
    Cache cache = cacheManager.getCache(CACHE);
    redis.onDataCommand(
        name -> {
          throw new IllegalStateException("hook failure");
        });

    cache.put("hook", "v");
    awaitKeyCount(1);

    assertThat(cache.get("hook", String.class)).isEqualTo("v");
  }

  private static void awaitKeyCount(int expected) {
    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(3))
        .until(() -> redis.keyCount() == expected);
  }
}
