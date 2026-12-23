package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import com.intentplatform.intentcontrollerms.persistence.IntentProjectionService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Characterisation tests for the Redis read cache (OpenSpec {@code cache-refresh-at-lifecycle},
 * ic-ms task 2.3): a corrupt entry is a miss, a failed cache write or removal never fails the
 * request, and the projection-driven moments (a new report, a lifecycle event) did the clearing 2.3
 * needed. Task 2.4 inverts those three: ADR-019 rule 3 makes a Kafka projection and a new report do
 * no cache work, so they are RED until task 2.5 removes the in-transaction clears. Real HTTP and a
 * real projection call against the real application, with the cache pointed at a {@link
 * FakeRedisServer}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachefailure;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
class RedisCacheFailureAndInvalidationFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();
  private static final ObjectMapper JSON = new ObjectMapper();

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

  // ---- a corrupt entry is a miss and is evicted -----------------------------------------------

  @Test
  @DisplayName("a corrupt single-intent entry is a miss: the source is read and the entry replaced")
  void corruptSingleEntryIsAMissAndIsEvicted() throws Exception {
    String id = seedIntent("INT-FI-A", "Alpha");
    get(INTENT_BASE + "/" + id);
    String key = redis().keysContaining(SINGLE_KEYS).get(0);
    plantKey(key, "this is {not json");
    redis().resetCommandHistory();

    ResponseEntity<String> response = get(INTENT_BASE + "/" + id);

    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(JSON.readTree(response.getBody()).path("name").asText()).isEqualTo("Alpha");
    assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
        .as("the corrupt entry was removed (commands: %s)", redis().dataCommandNames())
        .isGreaterThanOrEqualTo(1);
    assertThat(storedValue(key))
        .as("the entry now holds the freshly read source copy, not the planted text")
        .contains("Alpha")
        .doesNotContain("this is {not json");
  }

  @Test
  @DisplayName("a corrupt list entry is a miss: the source is read and the entry replaced")
  void corruptListEntryIsAMissAndIsEvicted() throws Exception {
    seedIntent("INT-FI-B", "Bravo");
    get(INTENT_BASE);
    String key = redis().keysContaining(LIST_KEYS).get(0);
    plantKey(key, "<<garbage>>");
    redis().resetCommandHistory();

    ResponseEntity<String> response = get(INTENT_BASE);

    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(JSON.readTree(response.getBody()).isArray()).isTrue();
    assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
        .as("the corrupt entry was removed (commands: %s)", redis().dataCommandNames())
        .isGreaterThanOrEqualTo(1);
    assertThat(storedValue(key))
        .as("the entry now holds a freshly read list, not the planted text")
        .contains("Bravo")
        .doesNotContain("<<garbage>>");
  }

  // ---- a failed cache write or removal never fails the request --------------------------------

  @Test
  @DisplayName("a read still succeeds when the cache write fails, and nothing is stored")
  void readSucceedsWhenTheCacheWriteFails() throws Exception {
    String id = seedIntent("INT-FI-C", "Charlie");
    redis().setMode(FakeRedisServer.Mode.WRITE_ERROR);

    ResponseEntity<String> single = get(INTENT_BASE + "/" + id);
    ResponseEntity<String> list = get(INTENT_BASE);

    assertThat(single.getStatusCode().value()).isEqualTo(200);
    assertThat(JSON.readTree(single.getBody()).path("name").asText()).isEqualTo("Charlie");
    assertThat(list.getStatusCode().value()).isEqualTo(200);
    assertThat(redis().keysContaining("")).as("no entry was written").isEmpty();
  }

  @Test
  @DisplayName("a termination still succeeds when the cache removal and clear fail")
  void terminationSucceedsWhenTheCacheRemovalFails() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertThat(redis().keysContaining(SINGLE_KEYS)).hasSize(1);
    assertThat(redis().keysContaining(LIST_KEYS)).hasSize(1);
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);

    ResponseEntity<String> terminated = terminateOverHttp(id);

    assertThat(terminated.getStatusCode().value()).isEqualTo(202);
    assertThat(redis().keysContaining(LIST_KEYS))
        .as("the failed clear left the entry to expire on its own")
        .hasSize(1);
  }

  @Test
  @DisplayName("a projection still succeeds when the cache removal and clear fail")
  void projectionSucceedsWhenTheCacheRemovalFails() {
    String id = seedIntent("INT-FI-D", "Delta");
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    redis().setMode(FakeRedisServer.Mode.CLEAR_ERROR);

    projectionService.project(
        "IntentAssuranceEvent", "evt-" + id + "-fail", eventPayload(id, "Active"));

    assertThat(intentRepository.findById(id).orElseThrow().getProjectedVersion()).isEqualTo("v1");
    assertThat(reportRepository.findByIntentIdOrderByCreatedAtDesc(id)).hasSize(1);
  }

  // ---- projections do no cache work (ADR-019 rule 3; inverted for task 2.4) ------------------

  @Test
  @DisplayName(
      "a lifecycle projection does no cache work: a plain read keeps the old content until a"
          + " no-cache read refreshes it")
  void lifecycleProjectionDoesNoCacheWork() throws Exception {
    String id = seedIntent("INT-FI-E", "Echo-old");
    String other = seedIntent("INT-FI-E2", "Other");
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE + "/" + other);
    get(INTENT_BASE);
    assertThat(redis().keysContaining(SINGLE_KEYS)).hasSize(2);
    assertThat(redis().keysContaining(LIST_KEYS)).hasSize(1);
    changeIntentNameInDatabase(id, "Echo-new");
    redis().resetCommandHistory();

    projectionService.project(
        "IntentAssuranceEvent", "evt-" + id + "-life", eventPayload(id, "Active"));

    assertThat(redis().dataCommandNames()).as("Redis commands during the projection").isEmpty();
    assertThat(redis().keysContaining(SINGLE_KEYS)).as("both entries stay").hasSize(2);
    assertThat(redis().keysContaining(LIST_KEYS)).as("the list entry stays").hasSize(1);
    assertThat(JSON.readTree(get(INTENT_BASE + "/" + id).getBody()).path("name").asText())
        .as("a plain read is bounded stale")
        .isEqualTo("Echo-old");
    assertThat(
            JSON.readTree(
                    get(INTENT_BASE + "/" + id, FunctionalTestJwtSupport.devopsToken(), true)
                        .getBody())
                .path("name")
                .asText())
        .as("a no-cache read is fresh from the database")
        .isEqualTo("Echo-new");
    assertThat(JSON.readTree(get(INTENT_BASE + "/" + id).getBody()).path("name").asText())
        .as("and it refreshed the entry")
        .isEqualTo("Echo-new");
  }

  @Test
  @DisplayName("a rejected-event projection does no cache work")
  void rejectedProjectionDoesNoCacheWork() {
    String id = seedIntent("INT-FI-F", "Foxtrot");
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertThat(redis().keysContaining(SINGLE_KEYS)).hasSize(1);
    assertThat(redis().keysContaining(LIST_KEYS)).hasSize(1);
    redis().resetCommandHistory();

    projectionService.project(
        "IntentRejectedEvent", "evt-" + id + "-rej", eventPayload(id, "Rejected"));

    assertThat(redis().dataCommandNames()).as("Redis commands during the projection").isEmpty();
    assertThat(redis().keysContaining(SINGLE_KEYS)).as("intent entry stays").hasSize(1);
    assertThat(redis().keysContaining(LIST_KEYS)).as("list entry stays").hasSize(1);
  }

  @Test
  @DisplayName(
      "a new report does no cache work: the report list and intent lists stay, and a no-cache"
          + " read of the report list is current")
  void newReportDoesNoCacheWork() throws Exception {
    String id = seedIntent("INT-FI-G", "Golf");
    seedReport(id);
    String reportListPath = INTENT_BASE + "/" + id + "/intentReport";
    assertThat(JSON.readTree(get(reportListPath).getBody())).hasSize(1);
    get(INTENT_BASE);
    // Keys stay distinct by prefix inside the list cache (gap 4).
    assertThat(redis().keysContaining(LIST_KEYS + "intent-report-list:")).hasSize(1);
    assertThat(redis().keysContaining(LIST_KEYS + "intent-list:")).hasSize(1);
    redis().resetCommandHistory();

    projectionService.project(
        "IntentAssuranceEvent", "evt-" + id + "-report", eventPayload(id, "Active"));

    assertThat(redis().dataCommandNames()).as("Redis commands during the projection").isEmpty();
    assertThat(redis().keysContaining(LIST_KEYS + "intent-report-list:"))
        .as("the report list entry stays")
        .hasSize(1);
    assertThat(redis().keysContaining(LIST_KEYS + "intent-list:"))
        .as("the intent list entry stays")
        .hasSize(1);
    assertThat(JSON.readTree(get(reportListPath).getBody()))
        .as("a plain read of the report list is bounded stale")
        .hasSize(1);
    JsonNode fresh =
        JSON.readTree(get(reportListPath, FunctionalTestJwtSupport.devopsToken(), true).getBody());
    assertThat(fresh).as("a no-cache read is current").hasSize(2);
  }

  private static String eventPayload(String intentId, String lifecycleStatus) {
    ObjectNode body = JSON.createObjectNode();
    body.put("intentId", intentId);
    body.put("intentVersion", "v1");
    body.put("lifecycleStatus", lifecycleStatus);
    body.put("statusReason", "cache invalidation test");
    ObjectNode envelope = JSON.createObjectNode();
    envelope.set("body", body);
    return envelope.toString();
  }
}
