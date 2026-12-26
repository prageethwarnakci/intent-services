package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.intentplatform.intentdefinitionms.persistence.CacheEntryTimeToLive;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The time-left reader (OpenSpec change {@code cache-refresh-at-lifecycle}; ADR-019): PTTL -1 means
 * no expiry (full configured time), while -2 or 0 means the entry is gone or expired, so no time is
 * left and the caller must advertise max-age=0.
 */
class CacheEntryTimeToLiveTest {

  @ParameterizedTest(name = "PTTL {0} maps to {1}")
  @DisplayName("ADR-019: PTTL -1 means no expiry; -2, 0 and a negative mean no time left")
  @CsvSource(
      nullValues = "null",
      value = {"null,EMPTY", "-1,EMPTY", "-2,0", "0,0", "-5,0", "1,1", "29999,29999"})
  void pttlIsMappedToTimeLeft(Long pttl, String expected) {
    CacheEntryTimeToLive reader = readerBackedByPttl(pttl);

    var remaining = reader.remainingMillis(ReadCacheConfiguration.LIST_CACHE, "intent-def-list:a");

    if ("EMPTY".equals(expected)) {
      assertThat(remaining).isEmpty();
    } else {
      assertThat(remaining).hasValue(Long.parseLong(expected));
    }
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
