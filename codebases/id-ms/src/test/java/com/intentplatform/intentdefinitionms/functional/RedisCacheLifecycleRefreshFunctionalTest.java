package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.LifecycleRefreshFunctionalTestBase;
import java.util.List;
import org.assertj.core.api.SoftAssertions;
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
 * Refresh at the lifecycle moments (OpenSpec change {@code cache-refresh-at-lifecycle}, task 1.4;
 * ADR-019 rules 2 to 5), on the real application and a {@link FakeRedisServer}. Stale entries are
 * planted under the keys a moment must refresh, so a test fails when the entry is left alone, not
 * only when it is missing.
 *
 * <p>Expected production behaviour, whatever the method names: after the write commits the service
 * runs, for each affected single-item key, the read a {@code no-cache} request runs and stores the
 * result (or removes the entry when the source finds nothing), then removes every list entry, then
 * returns the write's response.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheLifecycleRefreshFunctionalTest extends LifecycleRefreshFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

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

  // ---- activation -----------------------------------------------------------------------------

  @ParameterizedTest(name = "activation by {0}")
  @ValueSource(strings = {"PUT", "PATCH"})
  @DisplayName(
      "ADR-019 rule 2, §3.12 Refresh: activation refreshes the current, new and previous version"
          + " and both draft entries, and removes every list entry")
  void activationRefreshesFiveEntriesAndRemovesEveryListEntry(String method) {
    String specKey = uniqueSpecKey("act");
    CreatedDraft previous = createGovernedDraft(specKey);
    assertThat(activate(previous, specKey, false).getStatusCode().value()).isEqualTo(200);
    String specId = previous.specId();
    CreatedDraft next = createGovernedDraft(specKey);
    String current = "id|" + specId + "|";
    String nextStored = storedVersionOf(next.draftId());
    String previousStored = storedVersionOf(previous.draftId());
    String newVersion = "id|" + specId + "|" + nextStored;
    String previousVersion = "id|" + specId + "|" + previousStored;
    String activatedDraft = "draft|" + next.draftId();
    String previousDraft = "draft|" + previous.draftId();
    String unrelated = "id|unrelated-" + specKey + "|";
    for (String shape :
        List.of(current, newVersion, previousVersion, activatedDraft, previousDraft, unrelated)) {
      plantStaleEntry(ITEMS, shape);
    }
    get(SPEC_BASE + "?limit=5", false);
    get(SPEC_BASE + "?limit=5&lifecycleStatus=ACTIVE", false);
    assertThat(hasAnyListEntry()).as("set-up: list entries are cached").isTrue();

    ResponseEntity<String> response = activate(next, specKey, "PATCH".equals(method));

    assertThat(response.getStatusCode().value()).as("the activation succeeds").isEqualTo(200);
    SoftAssertions.assertSoftly(
        softly -> {
          assertFresh(softly, "current version", current, "ACTIVE", nextStored);
          assertFresh(softly, "new active version", newVersion, "ACTIVE", nextStored);
          assertFresh(
              softly, "previous version, now retired", previousVersion, "RETIRED", previousStored);
          assertFresh(softly, "activated draft", activatedDraft, "ACTIVE", nextStored);
          assertFresh(
              softly, "previous active record's draft", previousDraft, "RETIRED", previousStored);
          softly
              .assertThat(hasEntry(ITEMS, unrelated))
              .as("an entry of another specification is not touched")
              .isTrue();
          softly.assertThat(hasAnyListEntry()).as("list entries after activation").isFalse();
          softly
              .assertThat(get(SPEC_BASE + "/" + specId, false).getBody())
              .as("plain read of the specification after activation")
              .contains("\"version\":\"" + nextStored + "\"")
              .doesNotContain(STALE_NAME);
        });
  }

  @Test
  @DisplayName(
      "ADR-019 rule 2 order: refreshed single items are stored, then lists are removed, both before"
          + " the write's response")
  void refreshesSingleItemsThenRemovesListsBeforeTheResponse() {
    String specKey = uniqueSpecKey("order");
    CreatedDraft previous = createGovernedDraft(specKey);
    activate(previous, specKey, false);
    CreatedDraft next = createGovernedDraft(specKey);
    get(SPEC_BASE + "?limit=5", false);
    redis().resetCommandHistory();

    ResponseEntity<String> response = activate(next, specKey, false);

    // Every Redis command is already on record when the response arrives: the calls were made
    // before the controller returned.
    List<String> commands = redis().dataCommandNames();
    int lastStore = lastIndexOf(commands, "SET", "PSETEX", "SETEX");
    int firstRemoval = firstIndexOf(commands, "SCAN", "UNLINK", "DEL");
    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(response.getStatusCode().value()).isEqualTo(200);
          softly
              .assertThat(commands.stream().filter(c -> !"GET".equals(c) && !"PTTL".equals(c)))
              .as("Redis commands issued by the activation: %s", commands)
              .isNotEmpty();
          softly
              .assertThat(lastStore)
              .as("a refreshed entry is stored: %s", commands)
              .isGreaterThanOrEqualTo(0);
          softly
              .assertThat(firstRemoval)
              .as("the list entries are removed: %s", commands)
              .isGreaterThanOrEqualTo(0);
          softly
              .assertThat(lastStore)
              .as("every single-item refresh comes before the first list removal: %s", commands)
              .isLessThan(firstRemoval);
        });
  }

  // ---- retire ---------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 3, §3.12 Refresh: retire removes the current entry, refreshes the version and"
          + " draft entries as RETIRED, and removes every list entry")
  void retireRemovesTheCurrentEntryAndRefreshesTheVersionAndDraft() {
    String specKey = uniqueSpecKey("retire");
    CreatedDraft draft = createGovernedDraft(specKey);
    ResponseEntity<String> activated = activate(draft, specKey, false);
    String specId = draft.specId();
    String etag = activated.getHeaders().getETag();
    String current = "id|" + specId + "|";
    String storedVersion = storedVersionOf(draft.draftId());
    String version = "id|" + specId + "|" + storedVersion;
    String draftKey = "draft|" + draft.draftId();
    assertThat(get(SPEC_BASE + "/" + specId, false).getStatusCode().value()).isEqualTo(200);
    assertThat(
            get(SPEC_BASE + "/" + specId + "?version=" + storedVersion, false)
                .getStatusCode()
                .value())
        .isEqualTo(200);
    assertThat(get(SPEC_BASE + "/draft/" + draft.draftId(), false).getStatusCode().value())
        .isEqualTo(200);
    get(SPEC_BASE + "?limit=5", false);
    assertThat(hasEntry(ITEMS, current)).as("set-up: current entry cached").isTrue();
    assertThat(hasEntry(ITEMS, version)).as("set-up: version entry cached").isTrue();
    assertThat(hasEntry(ITEMS, draftKey)).as("set-up: draft entry cached").isTrue();
    assertThat(hasAnyListEntry()).as("set-up: list entry cached").isTrue();

    ResponseEntity<String> retired = retire(specId, etag);

    assertThat(retired.getStatusCode().value()).as("the retire succeeds").isEqualTo(204);
    SoftAssertions.assertSoftly(
        softly -> {
          softly
              .assertThat(hasEntry(ITEMS, current))
              .as("the current-version entry is removed")
              .isFalse();
          assertFresh(softly, "retired version", version, "RETIRED", storedVersion);
          assertFresh(softly, "retired record's draft", draftKey, "RETIRED", storedVersion);
          softly.assertThat(hasAnyListEntry()).as("list entries after retire").isFalse();
        });
    assertThat(get(SPEC_BASE + "/" + specId, false).getStatusCode().value())
        .as("a plain read of the retired specification is served by the source: not found")
        .isEqualTo(404);
    assertThat(hasEntry(ITEMS, current)).as("a not-found read stores nothing").isFalse();
  }

  // ---- draft delete ---------------------------------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 4, §3.12 Refresh: a draft delete removes the draft entry and every list entry")
  void draftDeleteRemovesTheDraftEntryAndEveryListEntry() {
    CreatedDraft draft = createGovernedDraft(uniqueSpecKey("del"));
    String draftKey = "draft|" + draft.draftId();
    assertThat(get(SPEC_BASE + "/draft/" + draft.draftId(), false).getStatusCode().value())
        .isEqualTo(200);
    get(SPEC_BASE + "?limit=5", false);
    assertThat(hasEntry(ITEMS, draftKey)).as("set-up: draft entry cached").isTrue();
    assertThat(hasAnyListEntry()).as("set-up: list entry cached").isTrue();

    ResponseEntity<String> deleted = deleteDraft(draft.draftId(), draft.etag());

    assertThat(deleted.getStatusCode().value()).as("the delete succeeds").isEqualTo(204);
    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(hasEntry(ITEMS, draftKey)).as("the draft entry").isFalse();
          softly.assertThat(hasAnyListEntry()).as("list entries after the delete").isFalse();
          softly
              .assertThat(
                  get(SPEC_BASE + "/draft/" + draft.draftId(), false).getStatusCode().value())
              .as("a plain read of the deleted draft")
              .isEqualTo(404);
        });
  }

  // ---- no-cache read finds nothing ------------------------------------------------------------

  @Test
  @DisplayName(
      "ADR-019 rule 5, §3.12 Lookup: a no-cache read that finds nothing removes the stale entry")
  void noCacheReadThatFindsNothingRemovesTheStaleEntry() {
    String specId = "ghost-" + uniqueSpecKey("nc");
    String draftId = "ghost-draft-" + uniqueSpecKey("nc");
    plantStaleEntry(ITEMS, "id|" + specId + "|");
    plantStaleEntry(ITEMS, "draft|" + draftId);
    assertThat(hasEntry(ITEMS, "id|" + specId + "|")).as("set-up: planted").isTrue();

    ResponseEntity<String> single = get(SPEC_BASE + "/" + specId, true);
    ResponseEntity<String> draft = get(SPEC_BASE + "/draft/" + draftId, true);

    SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(single.getStatusCode().value()).as("no-cache single").isEqualTo(404);
          softly.assertThat(draft.getStatusCode().value()).as("no-cache draft").isEqualTo(404);
          softly
              .assertThat(hasEntry(ITEMS, "id|" + specId + "|"))
              .as("stale single-item entry after the no-cache read")
              .isFalse();
          softly
              .assertThat(hasEntry(ITEMS, "draft|" + draftId))
              .as("stale draft entry after the no-cache read")
              .isFalse();
        });
  }

  // ---- helpers --------------------------------------------------------------------------------

  private void assertFresh(
      SoftAssertions softly, String label, String shape, String status, String version) {
    JsonNode body = entryBody(ITEMS, shape);
    softly.assertThat(body).as("%s: entry %s holds a value", label, shape).isNotNull();
    if (body != null) {
      softly
          .assertThat(body.path("name").asText())
          .as("%s: not the stale entry", label)
          .isNotEqualTo(STALE_NAME);
      softly
          .assertThat(body.path("lifecycleStatus").asText())
          .as("%s: status", label)
          .isEqualTo(status);
      softly.assertThat(body.path("version").asText()).as("%s: version", label).isEqualTo(version);
    }
  }

  private static int lastIndexOf(List<String> commands, String... names) {
    int last = -1;
    for (int i = 0; i < commands.size(); i++) {
      if (List.of(names).contains(commands.get(i))) {
        last = i;
      }
    }
    return last;
  }

  private static int firstIndexOf(List<String> commands, String... names) {
    for (int i = 0; i < commands.size(); i++) {
      if (List.of(names).contains(commands.get(i))) {
        return i;
      }
    }
    return -1;
  }
}
