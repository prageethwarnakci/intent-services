package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * RED for OpenSpec change {@code cache-refresh-at-lifecycle}, task 2.4 (ic-ms; ADR-019 rule 14;
 * IC-AC-016): the same eight cache counters as id-ms with the {@code ic_ms_} prefix, following the
 * {@code ic_ms_cache_<what>_count} pattern, no tags. The two that exist keep their names; six are
 * added.
 *
 * <p>The recording methods {@link IcMsMetricsService} is expected to add (this test fixes their
 * names, as the id-ms test did; they are reached through reflection so the class compiles before
 * they exist): {@code recordCacheBypass()}, {@code recordCacheReadFailure()}, {@code
 * recordCacheWriteFailure()}, {@code recordCacheInvalidationFailure()}, {@code
 * recordCacheRefreshSourceFailure()} and {@code recordCacheEvictionFailure()}.
 */
class IcMsCacheMetricsNamingTest {

  private static final List<String> EXISTING =
      List.of("ic_ms_cache_hit_count", "ic_ms_cache_miss_count");

  private static final List<String> ADDED =
      List.of(
          "ic_ms_cache_bypass_count",
          "ic_ms_cache_read_failure_count",
          "ic_ms_cache_write_failure_count",
          "ic_ms_cache_invalidation_failure_count",
          "ic_ms_cache_refresh_source_failure_count",
          "ic_ms_cache_eviction_failure_count");

  private static final List<String> RECORDING_METHODS =
      List.of(
          "recordCacheBypass",
          "recordCacheReadFailure",
          "recordCacheWriteFailure",
          "recordCacheInvalidationFailure",
          "recordCacheRefreshSourceFailure",
          "recordCacheEvictionFailure");

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private final IcMsMetricsService metrics =
      new IcMsMetricsService(registry, mock(InternalEventOutboxRecordRepository.class));

  @Test
  @DisplayName("guard (passes today): the two existing cache counters keep their names")
  void theTwoExistingCounterNamesAreUnchanged() {
    for (String name : EXISTING) {
      assertThat(registry.find(name).counter()).as("counter %s", name).isNotNull();
    }
  }

  @Test
  @DisplayName("ADR-019 rule 14: the six added counters are registered with the same pattern")
  void theSixAddedCountersAreRegistered() {
    for (String name : ADDED) {
      assertThat(registry.find(name).counter()).as("counter %s", name).isNotNull();
    }
  }

  @Test
  @DisplayName("ADR-019 rule 14: each added counter is incremented by its recording method")
  void theRecordingMethodsIncrementTheAddedCounters() {
    for (String method : RECORDING_METHODS) {
      try {
        ReflectionTestUtils.invokeMethod(metrics, method);
      } catch (RuntimeException missing) {
        throw new AssertionError("IcMsMetricsService has no method " + method + "()", missing);
      }
    }

    for (String name : ADDED) {
      assertThat(registry.find(name).counter())
          .as("counter %s", name)
          .isNotNull()
          .satisfies(counter -> assertThat(counter.count()).isEqualTo(1.0));
    }
  }
}
