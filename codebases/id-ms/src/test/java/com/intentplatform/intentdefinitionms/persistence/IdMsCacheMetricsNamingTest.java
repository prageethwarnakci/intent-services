package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The cache counters (OpenSpec change {@code cache-refresh-at-lifecycle}, task 1.4; ADR-019 rule
 * 14): the six existing ones keep their names and two are added with the same {@code
 * id_ms_cache_<what>_count} pattern. The recording methods the service is expected to add on {@link
 * IdMsMetricsService}: {@code recordCacheRefreshSourceFailure()} and {@code
 * recordCacheEvictionFailure()}.
 */
class IdMsCacheMetricsNamingTest {

  private static final List<String> EXISTING =
      List.of(
          "id_ms_cache_hit_count",
          "id_ms_cache_miss_count",
          "id_ms_cache_bypass_count",
          "id_ms_cache_read_failure_count",
          "id_ms_cache_write_failure_count",
          "id_ms_cache_invalidation_failure_count");

  private static final List<String> ADDED =
      List.of("id_ms_cache_refresh_source_failure_count", "id_ms_cache_eviction_failure_count");

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private final IdMsMetricsService metrics =
      new IdMsMetricsService(registry, mock(WebhookDeliveryOutboxRepository.class));

  @Test
  @DisplayName("ADR-019 rule 14: the six existing cache counters keep their names")
  void theSixExistingCounterNamesAreUnchanged() {
    for (String name : EXISTING) {
      assertThat(registry.find(name).counter()).as("counter %s", name).isNotNull();
    }
  }

  @Test
  @DisplayName("ADR-019 rule 14: the two added counters are registered with the same pattern")
  void theTwoAddedCountersAreRegistered() {
    for (String name : ADDED) {
      assertThat(registry.find(name).counter()).as("counter %s", name).isNotNull();
    }
  }

  @Test
  @DisplayName("ADR-019 rule 14: each added counter is incremented by its recording method")
  void theRecordingMethodsIncrementTheAddedCounters() {
    ReflectionTestUtils.invokeMethod(metrics, "recordCacheRefreshSourceFailure");
    ReflectionTestUtils.invokeMethod(metrics, "recordCacheEvictionFailure");

    assertThat(registry.get(ADDED.get(0)).counter().count()).isEqualTo(1.0);
    assertThat(registry.get(ADDED.get(1)).counter().count()).isEqualTo(1.0);
  }
}
