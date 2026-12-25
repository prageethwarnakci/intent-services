package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import com.intentplatform.intentcontrollerms.persistence.IntentProjectionService;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.4 (ic-ms; ADR-019 rule 3;
 * specification 2.10 Refresh; IC-AC-010): every write that is not a lifecycle moment does no cache
 * work. That is PUT and PATCH without {@code submit}, create without {@code submit}, a status or
 * lifecycle projection received through Kafka (IntentRejectedEvent, IntentAssuranceEvent) and a new
 * IntentReport. Their entries and lists end with the cache time, so a plain read may return the
 * earlier content for up to that time (IC-AC-010), a {@code no-cache} read returns the latest and
 * refreshes the entry, and the next plain read returns it too.
 *
 * <p>No cache work means no Redis command at all, no counter and no log line, also while the
 * breaker is open. The tests that pass today because the write already did nothing are labelled
 * "guard (passes today)".
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachenowork;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheNoCacheWorkFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  private static final List<String> CACHE_COUNTERS =
      List.of(
          "ic_ms_cache_bypass_count",
          "ic_ms_cache_read_failure_count",
          "ic_ms_cache_write_failure_count",
          "ic_ms_cache_invalidation_failure_count",
          "ic_ms_cache_refresh_source_failure_count",
          "ic_ms_cache_eviction_failure_count");

  @Autowired private IntentProjectionService projectionService;

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @AfterAll
  static void stopRedis() {
    REDIS.close();
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  // ---- PUT and PATCH without submit -----------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"PUT", "PATCH"})
  @DisplayName(
      "ADR-019 rule 3, IC-AC-010: an update without submit does no cache work; a plain read may"
          + " return the old content, a no-cache read the new, and the next plain read the new")
  void anUpdateWithoutSubmitDoesNoCacheWork(String method) throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertThat(nameOf(get(INTENT_BASE + "/" + id))).isEqualTo("Cache move intent");
    redis().resetCommandHistory();

    ResponseEntity<String> updated =
        "PUT".equals(method)
            ? updateDraftByPutOverHttp(id, "Renamed draft")
            : updateDraftByPatchOverHttp(id, "Renamed draft");

    assertThat(updated.getStatusCode().value()).isEqualTo(200);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(redis().dataCommandNames())
              .as("Redis commands during the update")
              .isEmpty();
          softly.assertThat(hasKey(intentKey(id))).as("the entry stays").isTrue();
          softly
              .assertThat(redis().keysContaining(INTENT_LIST_KEYS))
              .as("the intent list stays")
              .hasSize(1);
        });
    assertThat(nameOf(get(INTENT_BASE + "/" + id)))
        .as("a plain read is bounded stale (IC-AC-010)")
        .isEqualTo("Cache move intent");
    assertThat(nameOf(get(INTENT_BASE + "/" + id, devops(), true)))
        .as("a no-cache read returns the latest")
        .isEqualTo("Renamed draft");
    assertThat(nameOf(get(INTENT_BASE + "/" + id)))
        .as("the no-cache read refreshed the entry")
        .isEqualTo("Renamed draft");
  }

  @Test
  @DisplayName("guard (passes today): create without submit makes no Redis command and keeps lists")
  void createWithoutSubmitDoesNoCacheWork() throws Exception {
    seedIntent("INT-NW-A", "Alpha");
    get(INTENT_BASE);
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("set-up: a cached list").hasSize(1);
    redis().resetCommandHistory();

    String id = createDraftOverHttp();

    assertThat(id).isNotBlank();
    assertThat(redis().dataCommandNames()).as("Redis commands during the create").isEmpty();
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("the list stays").hasSize(1);
  }

  // ---- projections received through Kafka -----------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 3, IC-AC-010: a rejected projection does no cache work; a plain read keeps the"
          + " earlier status, a no-cache read shows Rejected, the next plain read too")
  void aRejectedProjectionDoesNoCacheWork() {
    String id = seedIntent("INT-NW-B", "Bravo");
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    redis().resetCommandHistory();

    projectionService.project(
        "IntentRejectedEvent", "evt-" + id + "-rejected", eventPayload(id, "Rejected"));

    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(redis().dataCommandNames())
              .as("Redis commands during the projection")
              .isEmpty();
          softly.assertThat(hasKey(intentKey(id))).as("the entry stays").isTrue();
          softly
              .assertThat(redis().keysContaining(INTENT_LIST_KEYS))
              .as("the intent list stays")
              .hasSize(1);
        });
    assertThat(statusOf(get(INTENT_BASE + "/" + id)))
        .as("a plain read is bounded stale (IC-AC-010)")
        .isEqualTo("Active");
    assertThat(statusOf(get(INTENT_BASE + "/" + id, devops(), true)))
        .as("a no-cache read returns the latest")
        .isEqualTo("Rejected");
    assertThat(statusOf(get(INTENT_BASE + "/" + id)))
        .as("the no-cache read refreshed the entry")
        .isEqualTo("Rejected");
  }

  @Test
  @DisplayName(
      "ADR-019 rule 3, IC-AC-010: an assurance projection with a new report does no cache work;"
          + " the report list lags on a plain read and is current on a no-cache read")
  void anAssuranceProjectionWithANewReportDoesNoCacheWork() throws Exception {
    String id = seedIntent("INT-NW-C", "Charlie");
    seedReport(id);
    String reportListPath = INTENT_BASE + "/" + id + "/intentReport";
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertThat(json(get(reportListPath))).as("set-up: one cached report").hasSize(1);
    redis().resetCommandHistory();

    projectionService.project(
        "IntentAssuranceEvent", "evt-" + id + "-assurance", eventPayload(id, "Active"));

    assertThat(reportRepository.findByIntentIdOrderByCreatedAtDesc(id))
        .as("the projection stored a second report")
        .hasSize(2);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(redis().dataCommandNames())
              .as("Redis commands during the projection")
              .isEmpty();
          softly.assertThat(hasKey(intentKey(id))).as("the intent entry stays").isTrue();
          softly
              .assertThat(redis().keysContaining(INTENT_LIST_KEYS))
              .as("the intent list stays")
              .hasSize(1);
          softly
              .assertThat(redis().keysContaining(REPORT_LIST_KEYS))
              .as("the report list stays")
              .hasSize(1);
        });
    assertThat(json(get(reportListPath)))
        .as("a plain report list read is bounded stale (IC-AC-010)")
        .hasSize(1);
    assertThat(json(get(reportListPath, devops(), true)))
        .as("a no-cache read returns the latest")
        .hasSize(2);
    assertThat(json(get(reportListPath))).as("the no-cache read refreshed the list").hasSize(2);
  }

  // ---- no cache work while the breaker is open ------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "PUT without submit",
        "PATCH without submit",
        "create without submit",
        "rejected projection",
        "assurance projection with a new report"
      })
  @DisplayName(
      "guard (passes today): with the breaker open a write that does no cache work makes no Redis"
          + " call, counts nothing and logs nothing")
  void aWriteWithNoCacheWorkWhileTheBreakerIsOpenCountsAndLogsNothing(String write)
      throws Exception {
    String reader = seedIntent("INT-NW-D", "Delta");
    String draft = createDraftOverHttp();
    String target = seedIntent("INT-NW-E", "Echo");
    breakRedisUntilBreakerOpens(FakeRedisServer.Mode.SERVER_ERROR, reader);
    assertThat(redisBreakerIs(CircuitBreaker.State.OPEN)).as("set-up: breaker open").isTrue();
    int commandsBefore = redis().dataCommandCount();
    List<Double> countersBefore = CACHE_COUNTERS.stream().map(this::countOrZero).toList();
    int logMark = logMark();

    switch (write) {
      case "PUT without submit" ->
          assertThat(updateDraftByPutOverHttp(draft, "Renamed").getStatusCode().value())
              .isEqualTo(200);
      case "PATCH without submit" ->
          assertThat(updateDraftByPatchOverHttp(draft, "Renamed").getStatusCode().value())
              .isEqualTo(200);
      case "create without submit" -> assertThat(createDraftOverHttp()).isNotBlank();
      case "rejected projection" ->
          projectionService.project(
              "IntentRejectedEvent",
              "evt-" + target + "-open-rej",
              eventPayload(target, "Rejected"));
      case "assurance projection with a new report" ->
          projectionService.project(
              "IntentAssuranceEvent",
              "evt-" + target + "-open-assurance",
              eventPayload(target, "Active"));
      default -> throw new IllegalArgumentException(write);
    }

    List<Double> countersAfter = CACHE_COUNTERS.stream().map(this::countOrZero).toList();
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(redis().dataCommandCount() - commandsBefore)
              .as("Redis commands received while the breaker is open")
              .isZero();
          softly
              .assertThat(countersAfter)
              .as("cache counters %s", CACHE_COUNTERS)
              .isEqualTo(countersBefore);
          softly
              .assertThat(cacheWarningsSince(logMark))
              .as("no WARN or ERROR log about the cache or the breaker")
              .isEmpty();
        });
  }

  // ---- helpers --------------------------------------------------------------------------------

  private static String nameOf(ResponseEntity<String> response) {
    return json(response).path("name").asText();
  }

  private static String statusOf(ResponseEntity<String> response) {
    return json(response).path("lifecycleStatus").asText();
  }

  private static String devops() {
    return FunctionalTestJwtSupport.devopsToken();
  }

  private static String eventPayload(String intentId, String lifecycleStatus) {
    ObjectNode body = JSON.createObjectNode();
    body.put("intentId", intentId);
    body.put("intentVersion", "v1");
    body.put("lifecycleStatus", lifecycleStatus);
    body.put("statusReason", "no cache work test");
    ObjectNode envelope = JSON.createObjectNode();
    envelope.set("body", body);
    return envelope.toString();
  }
}
