package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.intentplatform.intentcontrollerms.persistence.CacheEntryTimeToLive;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The time-left reader (OpenSpec change {@code cache-refresh-at-lifecycle}, task 2.5; ADR-019):
 * with Redis off there is no backend to ask, so the answer is empty and the controllers serve the
 * configured time.
 */
class CacheEntryTimeToLiveTest {

  @Test
  @DisplayName("ADR-019: with Redis off the reader answers empty")
  void redisOffAnswersEmpty() {
    ReadCacheConfiguration configuration = new ReadCacheConfiguration();
    CacheEntryTimeToLive reader =
        configuration.cacheEntryTimeToLive(
            mock(CacheManager.class), new ExternalDependencyProperties(null, null, null, null));

    assertThat(reader.remainingMillis(ReadCacheConfiguration.SINGLE_RESOURCE_CACHE, "intent:i1"))
        .isEmpty();
    assertThat(reader.remainingMillis(ReadCacheConfiguration.LIST_CACHE, "intent-list:a"))
        .isEmpty();
  }

  @ParameterizedTest(name = "PTTL {0} maps to {1}")
  @DisplayName("ADR-019: PTTL -1 means no expiry; -2, 0 and a negative mean no time left")
  @CsvSource(
      nullValues = "null",
      value = {"null,EMPTY", "-1,EMPTY", "-2,0", "0,0", "-5,0", "1,1", "29999,29999"})
  void pttlIsMappedToTimeLeft(Long pttl, String expected) {
    CacheEntryTimeToLive reader = readerBackedByPttl(pttl);

    var remaining = reader.remainingMillis(ReadCacheConfiguration.LIST_CACHE, "intent-list:a");

    if ("EMPTY".equals(expected)) {
      assertThat(remaining).isEmpty();
    } else {
      assertThat(remaining).hasValue(Long.parseLong(expected));
    }
  }

  @Test
  @DisplayName("ADR-019: a Redis failure on the time-left read reaches the caller")
  void redisFailurePropagates() {
    LettuceConnectionFactory factory = mock(LettuceConnectionFactory.class);
    when(factory.getConnection()).thenThrow(new IllegalStateException("redis down"));
    ReadCacheConfiguration configuration = new ReadCacheConfiguration();
    ReflectionTestUtils.setField(configuration, "redisConnectionFactory", factory);
    CacheEntryTimeToLive reader =
        configuration.cacheEntryTimeToLive(
            mock(CacheManager.class), new ExternalDependencyProperties(null, null, null, null));

    assertThatThrownBy(
            () -> reader.remainingMillis(ReadCacheConfiguration.LIST_CACHE, "intent-list:a"))
        .isInstanceOf(IllegalStateException.class);
  }

  private static CacheEntryTimeToLive readerBackedByPttl(Long pttl) {
    RedisKeyCommands keyCommands = mock(RedisKeyCommands.class);
    when(keyCommands.pTtl(any(byte[].class))).thenReturn(pttl);
    RedisConnection connection = mock(RedisConnection.class);
    when(connection.keyCommands()).thenReturn(keyCommands);
    LettuceConnectionFactory factory = mock(LettuceConnectionFactory.class);
    when(factory.getConnection()).thenReturn(connection);
    ReadCacheConfiguration configuration = new ReadCacheConfiguration();
    ReflectionTestUtils.setField(configuration, "redisConnectionFactory", factory);
    return configuration.cacheEntryTimeToLive(
        mock(CacheManager.class), new ExternalDependencyProperties(null, null, null, null));
  }
}
