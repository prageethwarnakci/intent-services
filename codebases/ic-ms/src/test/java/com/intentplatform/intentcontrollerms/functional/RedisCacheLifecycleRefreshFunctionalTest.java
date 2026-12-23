package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.4 (ic-ms; ADR-019 rules 2 to 4;
 * specification 2.10 Refresh; IC-AC-010): at the two lifecycle moments (an Intent is submitted by
 * create, PUT or PATCH with {@code submit: true}; an Intent is terminated) the service, after the
 * commit and before it answers, refreshes the Intent entry through the read a {@code no-cache}
 * request runs and removes the cached Intent list entries. Nothing else is touched: IntentReport
 * lists and single reports get no cache work, and neither does another Intent's entry.
 *
 * <p>What the production change (task 2.5) must provide, as observed here: after a lifecycle moment
 * the entry {@code intent:<id>} holds the new representation (Acknowledged or Terminated), every
 * key under {@code ic-ms-list::intent-list:} is gone, and every key under {@code
 * ic-ms-list::intent-report-list:} and {@code ic-ms-single-resource::intent-report:} is still
 * there. The commands reach Redis, in order, before the HTTP response does, and only after the
 * database transaction has committed. The refresh uses the same read as a {@code no-cache} request,
 * so a {@code no-cache} read that finds nothing removes the entry (rule 2).
 *
 * <p>The cache is observed only through HTTP, the fake Redis command log and stored keys, so every
 * test compiles against today's code and fails on an assertion.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachelifecycle;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
class RedisCacheLifecycleRefreshFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  private static final Set<String> STORES = Set.of("SET", "PSETEX", "SETEX");
  private static final Set<String> REMOVALS = Set.of("SCAN", "DEL", "UNLINK");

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

  // ---- submission and termination refresh the entry and remove the intent lists ---------------

  @Test
  @DisplayName(
      "ADR-019 rule 2: create with submit stores the Acknowledged entry and removes the intent"
          + " lists")
  void createWithSubmitRefreshesTheEntryAndRemovesTheIntentLists() {
    seedIntent("INT-LR-A", "Alpha");
    get(INTENT_BASE);
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("set-up: a cached list").hasSize(1);
    redis().resetCommandHistory();

    ResponseEntity<String> created = createSubmittedOverHttp();

    assertThat(created.getStatusCode().value()).isEqualTo(201);
    String id = json(created).path("id").asText();
    assertStoredStatus(id, "Acknowledged");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("the cached intent lists are removed (commands: %s)", redis().dataCommandNames())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "ADR-019 rule 2: PUT with submit replaces the cached Draft entry with the Acknowledged one")
  void putWithSubmitRefreshesTheEntryAndRemovesTheIntentLists() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertStoredStatus(id, "Draft");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("set-up: a cached list").hasSize(1);
    redis().resetCommandHistory();

    ResponseEntity<String> submitted = submitByPutOverHttp(id);

    assertThat(submitted.getStatusCode().value()).isEqualTo(200);
    assertStoredStatus(id, "Acknowledged");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("the cached intent lists are removed (commands: %s)", redis().dataCommandNames())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "ADR-019 rule 2: PATCH with submit replaces the cached Draft entry with the Acknowledged"
          + " one")
  void patchWithSubmitRefreshesTheEntryAndRemovesTheIntentLists() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertStoredStatus(id, "Draft");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("set-up: a cached list").hasSize(1);
    redis().resetCommandHistory();

    ResponseEntity<String> submitted = submitByPatchOverHttp(id);

    assertThat(submitted.getStatusCode().value()).isEqualTo(200);
    assertStoredStatus(id, "Acknowledged");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("the cached intent lists are removed (commands: %s)", redis().dataCommandNames())
        .isEmpty();
  }

  @Test
  @DisplayName(
      "ADR-019 rule 2: termination stores the Terminated entry (it is not removed) and removes the"
          + " intent lists")
  void terminationRefreshesTheEntryToTerminatedAndRemovesTheIntentLists() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    assertStoredStatus(id, "Draft");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("set-up: a cached list").hasSize(1);
    redis().resetCommandHistory();

    ResponseEntity<String> terminated = terminateOverHttp(id);

    assertThat(terminated.getStatusCode().value()).isEqualTo(202);
    assertStoredStatus(id, "Terminated");
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("the cached intent lists are removed (commands: %s)", redis().dataCommandNames())
        .isEmpty();
    redis().resetCommandHistory();
    ResponseEntity<String> read = get(INTENT_BASE + "/" + id);
    assertThat(json(read).path("lifecycleStatus").asText())
        .as("a plain read at once afterwards shows the termination")
        .isEqualTo("Terminated");
    assertThat(redis().commandCount("GET"))
        .as("and is served from the refreshed entry")
        .isGreaterThanOrEqualTo(1);
  }

  // ---- nothing else is touched ----------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"create with submit", "PUT with submit", "PATCH with submit", "terminate"})
  @DisplayName(
      "ADR-019 rule 4: IntentReport lists, single reports and another Intent's entry are left"
          + " alone at every lifecycle moment, while the intent lists go")
  void reportEntriesAndOtherIntentsStayAtEveryMoment(String moment) throws Exception {
    String other = seedIntent("INT-LR-O", "Other");
    String otherReport = seedReport(other);
    String draft = createDraftOverHttp();
    String draftReport = seedReport(draft);
    get(INTENT_BASE + "/" + other);
    get(INTENT_BASE + "/" + other + "/intentReport/" + otherReport);
    get(INTENT_BASE + "/" + other + "/intentReport");
    get(INTENT_BASE + "/" + draft + "/intentReport/" + draftReport);
    get(INTENT_BASE + "/" + draft + "/intentReport");
    get(INTENT_BASE + "/" + draft);
    get(INTENT_BASE);
    List<String> reportKeys = redis().keysContaining("intent-report");
    assertThat(reportKeys).as("set-up: two single reports and two report lists").hasSize(4);
    assertThat(redis().keysContaining(INTENT_LIST_KEYS)).as("set-up: an intent list").hasSize(1);

    ResponseEntity<String> response = runMoment(moment, draft);

    assertThat(response.getStatusCode().is2xxSuccessful()).as("%s: %s", moment, response).isTrue();
    assertThat(redis().keysContaining(INTENT_LIST_KEYS))
        .as("the intent lists are removed (commands: %s)", redis().dataCommandNames())
        .isEmpty();
    assertThat(redis().keysContaining("intent-report"))
        .as(
            "report lists and single reports keep their entries (commands: %s)",
            redis().dataCommandNames())
        .containsExactlyElementsOf(reportKeys);
    assertThat(hasKey(intentKey(other))).as("another intent's entry stays").isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {"create with submit", "PUT with submit", "PATCH with submit", "terminate"})
  @DisplayName(
      "ADR-019 rule 2: the entry is stored first, then the lists are removed, and both are on"
          + " record when the response arrives")
  void refreshesTheEntryThenRemovesTheListsBeforeTheResponse(String moment) throws Exception {
    String draft = createDraftOverHttp();
    get(INTENT_BASE + "/" + draft);
    get(INTENT_BASE);
    redis().resetCommandHistory();

    ResponseEntity<String> response = runMoment(moment, draft);

    assertThat(response.getStatusCode().is2xxSuccessful()).as("%s: %s", moment, response).isTrue();
    List<String> commands = redis().dataCommandNames();
    int lastStore = -1;
    int firstRemoval = -1;
    for (int index = 0; index < commands.size(); index++) {
      if (STORES.contains(commands.get(index))) {
        lastStore = index;
      } else if (REMOVALS.contains(commands.get(index)) && firstRemoval < 0) {
        firstRemoval = index;
      }
    }
    assertThat(lastStore)
        .as("the entry is stored (commands: %s)", commands)
        .isGreaterThanOrEqualTo(0);
    assertThat(firstRemoval)
        .as("the lists are removed (commands: %s)", commands)
        .isGreaterThanOrEqualTo(0);
    assertThat(lastStore)
        .as("the last store comes before the first removal (commands: %s)", commands)
        .isLessThan(firstRemoval);
  }

  // ---- a no-cache read that finds nothing removes the entry -----------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 2: a no-cache read of an Intent the source does not have answers 404 and"
          + " removes its entry")
  void noCacheReadOfAnUnknownIntentRemovesTheStaleEntry() {
    String ghost = "INT-LR-GHOST";
    String key = intentKey(ghost);
    plantKey(key, "{\"body\":{\"id\":\"" + ghost + "\",\"name\":\"STALE\"},\"etag\":\"stale\"}");
    assertThat(hasKey(key)).as("set-up: the planted entry").isTrue();

    ResponseEntity<String> response = get(INTENT_BASE + "/" + ghost, devops(), true);

    assertThat(response.getStatusCode().value()).isEqualTo(404);
    assertThat(hasKey(key))
        .as("the entry is removed (commands: %s)", redis().dataCommandNames())
        .isFalse();
  }

  @Test
  @DisplayName(
      "ADR-019 rule 2: a no-cache read of an IntentReport the source does not have answers 404 and"
          + " removes its entry")
  void noCacheReadOfAnUnknownReportRemovesTheStaleEntry() {
    String intentId = seedIntent("INT-LR-R", "Report owner");
    String ghost = "IR-" + intentId + "-GHOST";
    String key = reportKey(intentId, ghost);
    plantKey(key, "{\"body\":{\"id\":\"" + ghost + "\",\"summary\":\"STALE\"},\"etag\":\"stale\"}");
    assertThat(hasKey(key)).as("set-up: the planted entry").isTrue();

    ResponseEntity<String> response =
        get(INTENT_BASE + "/" + intentId + "/intentReport/" + ghost, devops(), true);

    assertThat(response.getStatusCode().value()).isEqualTo(404);
    assertThat(hasKey(key))
        .as("the entry is removed (commands: %s)", redis().dataCommandNames())
        .isFalse();
  }

  // ---- after the commit -----------------------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"PUT with submit", "PATCH with submit", "terminate"})
  @DisplayName(
      "ADR-019: the cache work starts after the database commit, not inside the transaction")
  void theFirstCacheCommandArrivesAfterTheCommit(String moment) throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE + "/" + id);
    get(INTENT_BASE);
    String before = lifecycleStatusInDatabase(id);
    redis().resetCommandHistory();
    AtomicReference<String> seenAtTheFirstCommand = new AtomicReference<>();
    // The hook reads the row through another connection the moment the first store or removal
    // command arrives: a transaction that has not committed yet shows the old status.
    redis()
        .onDataCommand(
            name -> {
              if ((STORES.contains(name) || REMOVALS.contains(name))
                  && seenAtTheFirstCommand.get() == null) {
                seenAtTheFirstCommand.compareAndSet(null, lifecycleStatusInDatabase(id));
              }
            });

    ResponseEntity<String> response = runMoment(moment, id);
    redis().onDataCommand(null);

    assertThat(response.getStatusCode().is2xxSuccessful()).as("%s: %s", moment, response).isTrue();
    String after = lifecycleStatusInDatabase(id);
    assertThat(after).as("set-up: the moment changed the status").isNotEqualTo(before);
    assertThat(seenAtTheFirstCommand.get())
        .as(
            "status another connection saw when the first cache command arrived (commands: %s)",
            redis().dataCommandNames())
        .isEqualTo(after);
  }

  // ---- helpers --------------------------------------------------------------------------------

  /** Runs one lifecycle moment on the draft (create with submit makes its own intent). */
  private ResponseEntity<String> runMoment(String moment, String draftId) {
    return switch (moment) {
      case "create with submit" -> createSubmittedOverHttp();
      case "PUT with submit" -> submitByPutOverHttp(draftId);
      case "PATCH with submit" -> submitByPatchOverHttp(draftId);
      case "terminate" -> terminateOverHttp(draftId);
      default -> throw new IllegalArgumentException(moment);
    };
  }

  private void assertStoredStatus(String intentId, String expectedStatus) {
    JsonNode body = entryBody(intentKey(intentId));
    assertThat(body)
        .as("entry %s (commands: %s)", intentKey(intentId), redis().dataCommandNames())
        .isNotNull();
    assertThat(body.path("lifecycleStatus").asText())
        .as("lifecycleStatus of the stored entry")
        .isEqualTo(expectedStatus);
  }

  private String lifecycleStatusInDatabase(String intentId) {
    return jdbcTemplate.queryForObject(
        "select lifecycle_status from intent where id = ?", String.class, intentId);
  }

  private static String devops() {
    return com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport
        .devopsToken();
  }
}
