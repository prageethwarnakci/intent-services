package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for OpenSpec {@code cache-refresh-at-lifecycle} task 2.2 (ic-ms): the read cache moves from a
 * per-pod map to Redis. Real HTTP against the real application, with the cache pointed at a {@link
 * FakeRedisServer}; the assertions are on responses, on the keys and commands the fake Redis saw,
 * and on values planted with a raw client. Expected keys follow ADR-019 rule 1: the cache name, and
 * no caller and (for a single item) no {@code fields}; the full key text is deliberately not
 * pinned.
 *
 * <p>Nothing here names a class the cache move will create, so each test compiles today and fails
 * on an assertion until the behaviour exists. {@link
 * #aCallerWithoutTheRoleGetsTheErrorAndNoRedisCommand} is a guard that passes today and must keep
 * passing.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachemove;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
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
class RedisCacheMoveFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();
  private static final ObjectMapper JSON = new ObjectMapper();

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

  // ---- cache names ----------------------------------------------------------------------------

  @Test
  @DisplayName("a single intent is stored under the ic-ms-single-resource cache name")
  void singleIntentIsStoredUnderTheSingleResourceCacheName() {
    String id = seedIntent("INT-CM-A", "Alpha");

    assertThat(get(INTENT_BASE + "/" + id).getStatusCode().value()).isEqualTo(200);

    assertThat(redis().keysContaining(SINGLE_KEYS))
        .as("keys under %s (all keys: %s)", SINGLE_KEYS, redis().keysContaining(""))
        .hasSize(1);
  }

  @Test
  @DisplayName("an intent list is stored under the ic-ms-list cache name")
  void intentListIsStoredUnderTheListCacheName() {
    seedIntent("INT-CM-B", "Bravo");

    assertThat(get(INTENT_BASE).getStatusCode().value()).isEqualTo(200);

    assertThat(redis().keysContaining(LIST_KEYS))
        .as("keys under %s (all keys: %s)", LIST_KEYS, redis().keysContaining(""))
        .hasSize(1);
  }

  @Test
  @DisplayName("a single report and a report list use the same two cache names")
  void singleReportAndReportListUseTheSameTwoCacheNames() {
    String intentId = seedIntent("INT-CM-C", "Charlie");
    String reportId = seedReport(intentId);

    assertThat(
            get(INTENT_BASE + "/" + intentId + "/intentReport/" + reportId).getStatusCode().value())
        .isEqualTo(200);
    assertThat(get(INTENT_BASE + "/" + intentId + "/intentReport").getStatusCode().value())
        .isEqualTo(200);

    assertThat(redis().keysContaining(SINGLE_KEYS)).as("single report entry").hasSize(1);
    assertThat(redis().keysContaining(LIST_KEYS)).as("report list entry").hasSize(1);
  }

  // ---- reads come from Redis ------------------------------------------------------------------

  @Test
  @DisplayName("a second read is served from Redis, not the database")
  void secondReadIsServedFromRedis() throws Exception {
    String id = seedIntent("INT-CM-D", "Delta-old");
    String first = get(INTENT_BASE + "/" + id).getBody();
    changeIntentNameInDatabase(id, "Delta-new");
    redis().resetCommandHistory();

    String second = get(INTENT_BASE + "/" + id).getBody();

    assertThat(JSON.readTree(first).path("name").asText()).isEqualTo("Delta-old");
    assertThat(JSON.readTree(second).path("name").asText())
        .as("a plain read returns the cached copy, not the changed row")
        .isEqualTo("Delta-old");
    assertThat(redis().commandCount("GET"))
        .as("GET commands that reached Redis")
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  @DisplayName("a no-cache read returns the source and rewrites the entry")
  void noCacheReadReturnsTheSourceAndRewritesTheEntry() throws Exception {
    String id = seedIntent("INT-CM-E", "Echo-old");
    get(INTENT_BASE + "/" + id);
    changeIntentNameInDatabase(id, "Echo-new");
    redis().resetCommandHistory();

    ResponseEntity<String> noCache =
        get(INTENT_BASE + "/" + id, FunctionalTestJwtSupport.devopsToken(), true);
    String plainAfter = get(INTENT_BASE + "/" + id).getBody();

    assertThat(JSON.readTree(noCache.getBody()).path("name").asText())
        .as("no-cache returns the latest state")
        .isEqualTo("Echo-new");
    assertThat(writeCommandCount())
        .as("a write reached Redis to replace the entry (commands: %s)", redis().dataCommandNames())
        .isGreaterThanOrEqualTo(1);
    assertThat(JSON.readTree(plainAfter).path("name").asText())
        .as("the next plain read serves the rewritten entry")
        .isEqualTo("Echo-new");
    assertThat(redis().keysContaining(SINGLE_KEYS)).as("still one entry").hasSize(1);
  }

  // ---- full item cached, fields applied after the read ----------------------------------------

  @Test
  @DisplayName("two fields projections of one intent share one entry holding the full item")
  void twoFieldsProjectionsOfOneIntentShareOneEntry() throws Exception {
    String id = seedIntent("INT-CM-F", "Foxtrot");

    JsonNode idAndName = JSON.readTree(get(INTENT_BASE + "/" + id + "?fields=id,name").getBody());
    JsonNode statusOnly =
        JSON.readTree(get(INTENT_BASE + "/" + id + "?fields=lifecycleStatus").getBody());

    assertThat(fieldNames(idAndName))
        .as("response for fields=id,name")
        .containsExactly("id", "name");
    assertThat(fieldNames(statusOnly))
        .as("response for fields=lifecycleStatus")
        .containsExactly("lifecycleStatus");
    List<String> keys = redis().keysContaining(SINGLE_KEYS);
    assertThat(keys).as("one entry per intent, whatever fields were asked").hasSize(1);
    assertThat(keys.get(0))
        .as("a single-item key does not carry fields")
        .doesNotContain("fields", "id,name");
    assertThat(storedValue(keys.get(0)))
        .as("the stored value is the full item, including a field neither projection asked for")
        .contains("description-not-in-any-projection")
        .contains("lifecycleStatus");
  }

  @Test
  @DisplayName("two fields projections of one report share one entry holding the full item")
  void twoFieldsProjectionsOfOneReportShareOneEntry() throws Exception {
    String intentId = seedIntent("INT-CM-G", "Golf");
    String reportId = seedReport(intentId);
    String path = INTENT_BASE + "/" + intentId + "/intentReport/" + reportId;

    JsonNode idAndName = JSON.readTree(get(path + "?fields=id,name").getBody());
    JsonNode hrefOnly = JSON.readTree(get(path + "?fields=href").getBody());

    assertThat(fieldNames(idAndName))
        .as("response for fields=id,name")
        .containsExactly("id", "name");
    assertThat(fieldNames(hrefOnly)).as("response for fields=href").containsExactly("href");
    List<String> keys = redis().keysContaining(SINGLE_KEYS);
    assertThat(keys).as("one entry per report, whatever fields were asked").hasSize(1);
    assertThat(keys.get(0))
        .as("a single-item key does not carry fields")
        .doesNotContain("fields", "id,name");
    assertThat(storedValue(keys.get(0)))
        .as("the stored value is the full report, including fields neither projection asked for")
        .contains("creationDate")
        .contains("IntentReport");
  }

  @Test
  @DisplayName("list keys keep fields: two fields values give two list entries")
  void listKeysKeepFields() {
    seedIntent("INT-CM-H", "Hotel");

    assertThat(get(INTENT_BASE + "?fields=id").getStatusCode().value()).isEqualTo(200);
    assertThat(get(INTENT_BASE + "?fields=name").getStatusCode().value()).isEqualTo(200);

    assertThat(redis().keysContaining(LIST_KEYS))
        .as("ADR-019 rule 1: a list key is the request shape, so fields separates entries")
        .hasSize(2);
  }

  // ---- request-only key -----------------------------------------------------------------------

  @Test
  @DisplayName("callers with different names and roles share one entry, for an item and a list")
  void callersWithDifferentNamesAndRolesShareOneEntry() {
    String id = seedIntent("INT-CM-I", "India");
    String busops = FunctionalTestJwtSupport.busopsToken();
    String devops = FunctionalTestJwtSupport.devopsToken();

    String itemFirst = get(INTENT_BASE + "/" + id, devops).getBody();
    String itemSecond = get(INTENT_BASE + "/" + id, busops).getBody();
    get(INTENT_BASE, devops);
    get(INTENT_BASE, busops);

    List<String> itemKeys = redis().keysContaining(SINGLE_KEYS);
    List<String> listKeys = redis().keysContaining(LIST_KEYS);
    assertThat(itemKeys).as("single-item entries").hasSize(1);
    assertThat(listKeys).as("list entries").hasSize(1);
    assertThat(itemKeys.get(0) + listKeys.get(0))
        .as("a key holds no caller name and no role")
        .doesNotContain("tester-", "devops", "busops");
    assertThat(itemSecond)
        .as("the second caller is served the first caller's entry")
        .isEqualTo(itemFirst);
  }

  @Test
  @DisplayName(
      "guard (passes today): a caller without the role gets the error and no Redis command")
  void aCallerWithoutTheRoleGetsTheErrorAndNoRedisCommand() {
    String id = seedIntent("INT-CM-J", "Juliet");
    redis().resetCommandHistory();

    ResponseEntity<String> forbidden =
        get(INTENT_BASE + "/" + id, FunctionalTestJwtSupport.noGovernanceRoleToken());

    assertThat(forbidden.getStatusCode().value()).isEqualTo(403);
    assertThat(redis().dataCommandCount())
        .as("authorisation is decided before the cache is consulted")
        .isZero();
  }

  // ---- SCAN-based clear and prefix isolation --------------------------------------------------

  @Test
  @DisplayName("termination clears the intent lists with SCAN and never KEYS")
  void terminationClearsIntentListsWithScanAndNeverKeys() throws Exception {
    String id = createDraftOverHttp();
    get(INTENT_BASE);
    assertThat(redis().keysContaining(LIST_KEYS))
        .as("a list entry exists before termination")
        .hasSize(1);
    redis().resetCommandHistory();

    assertThat(terminateOverHttp(id).getStatusCode().value()).isEqualTo(202);

    assertThat(redis().clearCountFor("ic-ms-list"))
        .as("SCAN clears of the list cache (commands: %s)", redis().dataCommandNames())
        .isGreaterThanOrEqualTo(1);
    assertThat(redis().commandCount("KEYS")).as("KEYS commands").isZero();
    assertThat(redis().keysContaining(LIST_KEYS)).as("the list entry is gone").isEmpty();
  }

  @Test
  @DisplayName("a clear leaves keys under another prefix untouched")
  void aClearLeavesKeysUnderAnotherPrefixUntouched() throws Exception {
    String id = createDraftOverHttp();
    // Another service's keys on the shared non-production Redis, and a foreign namespace.
    plantKey("intent:id-ms-list::planted", "id-ms-list");
    plantKey("intent:id-ms-single-resource::planted", "id-ms-single");
    plantKey("other:ic-ms-list::planted", "other-namespace");
    get(INTENT_BASE);
    assertThat(redis().keysContaining(LIST_KEYS))
        .as("an ic-ms list entry exists before termination")
        .hasSize(1);
    redis().resetCommandHistory();

    assertThat(terminateOverHttp(id).getStatusCode().value()).isEqualTo(202);

    assertThat(redis().keysContaining(LIST_KEYS)).as("the ic-ms list entry is gone").isEmpty();
    assertThat(redis().keysContaining("planted"))
        .as("keys under another cache name or namespace survive the clear")
        .containsExactlyInAnyOrder(
            "intent:id-ms-list::planted",
            "intent:id-ms-single-resource::planted",
            "other:ic-ms-list::planted");
    assertThat(redis().scanPatterns())
        .as("a clear scans only under the ic-ms cache names")
        .isNotEmpty()
        .allSatisfy(pattern -> assertThat(pattern).startsWith("intent:ic-ms-"));
  }

  private static Set<String> fieldNames(JsonNode node) {
    Set<String> names = new TreeSet<>();
    node.fieldNames().forEachRemaining(names::add);
    return names;
  }
}
