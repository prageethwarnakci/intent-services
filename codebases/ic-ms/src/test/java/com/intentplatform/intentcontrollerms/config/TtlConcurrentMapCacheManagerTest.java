package com.intentplatform.intentcontrollerms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;

class TtlConcurrentMapCacheManagerTest {

  @Test
  void anEntryIsServedUntilItsTtlElapses() throws InterruptedException {
    TtlConcurrentMapCacheManager manager =
        new TtlConcurrentMapCacheManager(
            new String[] {"single"}, Map.of("single", Duration.ofMillis(50)));
    Cache cache = manager.getCache("single");

    cache.put("key", "value");
    assertThat(cache.get("key")).isNotNull();
    assertThat(cache.get("key").get()).isEqualTo("value");

    Thread.sleep(80);

    assertThat(cache.get("key")).isNull();
  }

  @Test
  void eachCacheNameExpiresOnItsOwnTtl() throws InterruptedException {
    TtlConcurrentMapCacheManager manager =
        new TtlConcurrentMapCacheManager(
            new String[] {"short", "long"},
            Map.of("short", Duration.ofMillis(50), "long", Duration.ofSeconds(30)));
    Cache shortCache = manager.getCache("short");
    Cache longCache = manager.getCache("long");

    shortCache.put("key", "value");
    longCache.put("key", "value");
    Thread.sleep(80);

    assertThat(shortCache.get("key")).as("short-lived cache").isNull();
    assertThat(longCache.get("key")).as("long-lived cache").isNotNull();
  }

  @Test
  void aCacheNameWithoutAConfiguredTtlFallsBackToTheDefaultNeverExpiringBehaviour()
      throws InterruptedException {
    TtlConcurrentMapCacheManager manager =
        new TtlConcurrentMapCacheManager(new String[] {"untimed"}, Map.of());
    Cache cache = manager.getCache("untimed");

    cache.put("key", "value");
    Thread.sleep(20);

    assertThat(cache.get("key")).isNotNull();
    assertThat(cache.get("key").get()).isEqualTo("value");
  }

  @Test
  void evictRemovesTheEntryAndItsTrackedExpiry() {
    TtlConcurrentMapCacheManager manager =
        new TtlConcurrentMapCacheManager(
            new String[] {"single"}, Map.of("single", Duration.ofSeconds(30)));
    Cache cache = manager.getCache("single");

    cache.put("key", "value");
    cache.evict("key");

    assertThat(cache.get("key")).isNull();
  }

  @Test
  void clearRemovesEveryEntry() {
    TtlConcurrentMapCacheManager manager =
        new TtlConcurrentMapCacheManager(
            new String[] {"single"}, Map.of("single", Duration.ofSeconds(30)));
    Cache cache = manager.getCache("single");

    cache.put("key1", "value1");
    cache.put("key2", "value2");
    cache.clear();

    assertThat(cache.get("key1")).isNull();
    assertThat(cache.get("key2")).isNull();
  }
}
