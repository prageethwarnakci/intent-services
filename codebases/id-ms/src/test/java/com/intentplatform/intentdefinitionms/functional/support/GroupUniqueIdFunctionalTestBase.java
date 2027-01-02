package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.FIRST_GROUP;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.KEY_PREFIX;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.MIRROR;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.PATCH;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.PUT;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.SECOND_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows.Row;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * A new lineage never shares an {@code id} with another {@code specKey} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.22, answer 14; capability {@code
 * id-ms-group-binding}, requirement "A new lineage never shares an id with another specKey";
 * ID-AC-043; ID MS specification 3.2 and 5.1). The same cases run in {@code enforce} and {@code
 * observe}; a subclass names the mode and registers its rules file.
 *
 * <p>The keys of a pair differ by one character ({@code x.wifi} and {@code x-wifi}) and derive the
 * same slug, so before the fix both gave the plain id {@code ispec-x-wifi}: the rows of two keys
 * shared one id, and a group bound to one key activated its draft, retired the ACTIVE row of the
 * other key and named it in {@code previousActiveSpecification}. Every key here starts with {@code
 * uid-} and is unique to its test, because the shared test database holds the rows of every other
 * test and a test can only say "no other key holds this id" about a key nobody else uses; the rows
 * are removed after each test.
 *
 * <p>Seeding goes through the API. A test that needs no group seeds through a group with no entry
 * (the unconfigured default {@code coarse-only} meets no binding); a test that reads a key "through
 * its own group" or activates as a group bound only to one key uses {@code uid1} and {@code uid2},
 * bound to the first and the second key of the pairs the rules file lists.
 */
public abstract class GroupUniqueIdFunctionalTestBase extends GroupBindingFunctionalTestBase {

  private static final String DRAFT_ROUTE = SPEC_BASE + "/draft/";

  /** Iterations of the race test: two colliding first drafts at the same moment, a fresh pair. */
  private static final int RACE_ITERATIONS = 40;

  /**
   * The longest slug a draft can be created for: {@code id-draft-} (9), the slug, a hyphen and an
   * eight character token give 128 characters, the width of the {@code draft_id} column. The
   * suffixed id {@code ispec-<slug>-<token>} then has 125 of the 128 characters of {@code spec_id}.
   */
  private static final int CREATE_LIMIT_SLUG_LENGTH = 110;

  /**
   * The longest slug a draft can be created and then activated for: the {@code ETag} of a row is
   * its draft id, {@code -r} and the epoch milliseconds (15 characters more than the draft id), and
   * the {@code etag} column holds 128, so a draft id of 114 characters or more cannot be activated
   * (today that failure answers {@code 409 VERSION_CONFLICT}). 95 gives a draft id of 113 and an
   * {@code ETag} of exactly 128. This limit exists before the fix and is not the fix's to move.
   */
  private static final int LIFECYCLE_LIMIT_SLUG_LENGTH = 95;

  private static final int ID_COLUMN_LENGTH = 128;

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  /** The mode of this subclass: its rules file and the tag in the keys of its bound pairs. */
  protected abstract Mode mode();

  @AfterEach
  void removeTheRowsOfTheUniqueIdKeys() {
    recordRepository.findAll().stream()
        .filter(row -> row.getSpecKey().toLowerCase(Locale.ROOT).startsWith(KEY_PREFIX))
        .forEach(recordRepository::delete);
  }

  // ---- keys -------------------------------------------------------------------------------------

  /** Two different keys that derive the same plain id. */
  private record Keys(String first, String second) {}

  private static String shortToken() {
    return UUID.randomUUID().toString().substring(0, 8);
  }

  /** A pair no other test uses, for a test that needs no group. */
  private static Keys freshPair(String label) {
    String stem = KEY_PREFIX + shortToken() + "-" + label;
    return new Keys(stem + ".wifi", stem + "-wifi");
  }

  /**
   * A pair the rules file of the mode lists: {@code uid1} holds the first, {@code uid2} the second.
   */
  private Keys boundPair(String purpose) {
    return new Keys(mode().firstKey(purpose), mode().secondKey(purpose));
  }

  /** A pair whose shared slug is exactly {@code slugLength} characters. */
  private static Keys pairWithSlugLength(int slugLength) {
    String head = KEY_PREFIX + shortToken() + "-";
    int filler = slugLength - head.length() - 1;
    String before = "w".repeat(filler / 2);
    String after = "w".repeat(filler - filler / 2);
    return new Keys(head + before + "." + after, head + before + "-" + after);
  }

  /** The slug the service derives from a key: lower case, runs of other characters to a hyphen. */
  private static String slugOf(String key) {
    String slug =
        key.toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9]+", "-")
            .replaceAll("^-+", "")
            .replaceAll("-+$", "");
    return slug.isBlank() ? "spec" : slug;
  }

  // ---- requests ---------------------------------------------------------------------------------

  private static String draftBody(String specKey, String name) {
    return "{\"specKey\": \""
        + specKey
        + "\", \"name\": \""
        + name
        + "\", \"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}],"
        + " \"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\","
        + " \"iri\": \"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json\"},"
        + " \"targetEntitySchema\": {\"@schemaLocation\": \"https://ime.example.com/schema.json\","
        + " \"schemaHash\": \"sha256:abcdef\"}}";
  }

  /** {@code POST} of a draft of {@code specKey} as a caller of {@code group}. */
  private Reply createReply(String group, String specKey) {
    return post(
        SPEC_BASE, Request.with(devops()).group(group).body(draftBody(specKey, markerName("uid"))));
  }

  private Reply readById(String group, String specId) {
    return get(SPEC_BASE + "/" + specId, Request.with(devops()).group(group));
  }

  private String idOf(Reply reply) {
    return json(reply).path("id").asText();
  }

  private enum Activation {
    PUT,
    PATCH
  }

  /** The activation of a draft by {@code PUT} (the governed payload) or {@code PATCH}. */
  private Reply activateAs(
      Activation how, String group, String draftId, String etag, String specKey) {
    if (how == Activation.PUT) {
      return activateDraftAs(devops(), group, draftId, etag, specKey);
    }
    return send(
        HttpMethod.PATCH,
        SPEC_BASE + "/draft/" + draftId,
        Request.with(devops())
            .group(group)
            .ifMatch(etag)
            .body("{\"lifecycleStatus\": \"ACTIVE\"}"));
  }

  /** What a test needs to name about a specification it created and activated through the API. */
  private record Made(String specKey, String specId, String draftId, String version) {}

  /** A draft of {@code specKey} created and activated by {@code group}, both through the API. */
  private Made createAndActivate(String group, String specKey) {
    Reply created = createReply(group, specKey);
    assertThat(created.status())
        .as("create a draft of %s: %s", specKey, created.shortBody())
        .isEqualTo(201);
    String draftId = draftIdOf(created);
    Reply activated = activateAs(Activation.PUT, group, draftId, created.header("ETag"), specKey);
    assertThat(activated.status())
        .as("activate the draft of %s: %s", specKey, activated.shortBody())
        .isEqualTo(200);
    JsonNode body = json(activated);
    return new Made(specKey, body.path("id").asText(), draftId, body.path("version").asText());
  }

  // ---- the state of rows ------------------------------------------------------------------------

  /** Every field a write could change on a row. */
  private record RowImage(
      String specId,
      String specKey,
      String draftId,
      String status,
      String version,
      String etag,
      String body,
      Instant createdAt,
      Instant updatedAt,
      Instant activatedAt,
      Instant retiredAt) {}

  private RowImage imageOf(String draftId) {
    IntentSpecificationRecord row =
        recordRepository
            .findByDraftId(draftId)
            .orElseThrow(() -> new AssertionError("no row for the draft " + draftId));
    return new RowImage(
        row.getSpecId(),
        row.getSpecKey(),
        row.getDraftId(),
        String.valueOf(row.getLifecycleStatus()),
        row.getVersion(),
        row.getEtag(),
        row.getResourceBody(),
        row.getCreatedAt(),
        row.getUpdatedAt(),
        row.getActivatedAt(),
        row.getRetiredAt());
  }

  private List<IntentSpecificationRecord> rowsHoldingId(String specId) {
    return recordRepository.findAll().stream()
        .filter(row -> specId.equals(row.getSpecId()))
        .toList();
  }

  private Set<String> idsOf(String specKey) {
    return recordRepository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
        .map(IntentSpecificationRecord::getSpecId)
        .collect(Collectors.toCollection(TreeSet::new));
  }

  /** The ids that rows of both keys hold: empty when no id is shared. */
  private List<String> idsHeldByBothKeys(Keys keys) {
    Set<String> shared = idsOf(keys.first());
    shared.retainAll(idsOf(keys.second()));
    return List.copyOf(shared);
  }

  // ---- the events a test watches ----------------------------------------------------------------

  /**
   * A subscription that matches every event, placed directly in the store: no callback is
   * contacted, because delivery only follows outbox rows, and it is removed with its rows when the
   * test ends. Placed after the setup of a test, so the events it sees are those of the request
   * under test.
   */
  private IntentSpecificationSubscriptionRecord matchAllSubscription() {
    return subscriptionRepository.save(
        new IntentSpecificationSubscriptionRecord(
            "sub-uid-" + UUID.randomUUID(),
            "https://consumer.example.com/listener/unique-id-events",
            "",
            "subscription-unique-id-v1",
            "{\"id\":\"unique-id\"}"));
  }

  private List<WebhookDeliveryOutboxRecord> outboxRowsOf(
      IntentSpecificationSubscriptionRecord subscription) {
    return outboxRepository.findAll().stream()
        .filter(row -> subscription.getSubscriptionId().equals(row.getSubscriptionId()))
        .toList();
  }

  /** The events queued for the subscription as {@code <specKey> <lifecycleStatus>}. */
  private List<String> eventsOf(IntentSpecificationSubscriptionRecord subscription) {
    List<String> events = new ArrayList<>();
    for (WebhookDeliveryOutboxRecord row : outboxRowsOf(subscription)) {
      JsonNode specification =
          readTree(row.getPayloadBody()).path("event").path("intentSpecification");
      events.add(
          specification.path("specKey").asText()
              + " "
              + specification.path("lifecycleStatus").asText());
    }
    return events;
  }

  private void removeSubscriptionAndEvents(IntentSpecificationSubscriptionRecord subscription) {
    outboxRepository.deleteAll(outboxRowsOf(subscription));
    subscriptionRepository.delete(subscription);
  }

  // ---- 1. the first draft of a colliding key ---------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-043: the first draft of a key that derives the id of another key's ACTIVE specification gets a different id")
  void theFirstDraftOfACollidingKeyGetsADifferentId() {
    Keys keys = freshPair("first");
    Made active = createAndActivate(UNCONFIGURED_GROUP, keys.first());

    Reply created = createReply(UNCONFIGURED_GROUP, keys.second());

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    String id = idOf(created);
    String draftId = draftIdOf(created);
    String href = DRAFT_ROUTE + draftId;
    SoftAssertions.assertSoftly(
        soft -> {
          soft.assertThat(id)
              .as(
                  "the draft of %s took the id %s that %s holds (the second key's id equals the first's)",
                  keys.second(), active.specId(), keys.first())
              .isNotEqualTo(active.specId());
          soft.assertThat(rowsHoldingId(id))
              .as("the rows that hold the id %s of the new draft", id)
              .extracting(IntentSpecificationRecord::getDraftId)
              .containsExactly(draftId);
          soft.assertThat(json(created).path("href").asText()).as("href").isEqualTo(href);
          soft.assertThat(created.header("Location")).as("Location").endsWith(href);
        });
    Reply read = get(href, Request.with(devops()).group(UNCONFIGURED_GROUP));
    assertThat(read.status()).as("the draft at its href: %s", read.shortBody()).isEqualTo(200);
    assertThat(idOf(read)).as("the id of the draft read at its href").isEqualTo(id);
  }

  // ---- 2. later drafts of the colliding key ----------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-043: a further draft of the colliding key reuses the first draft's id, and its activation succeeds without 409")
  void furtherDraftsOfTheCollidingKeyReuseTheFirstDraftsIdAndActivateWithoutConflict() {
    Keys keys = freshPair("later");
    Made active = createAndActivate(UNCONFIGURED_GROUP, keys.first());
    RowImage activeBefore = imageOf(active.draftId());
    Reply first = createReply(UNCONFIGURED_GROUP, keys.second());
    Reply second = createReply(UNCONFIGURED_GROUP, keys.second());
    Reply third = createReply(UNCONFIGURED_GROUP, keys.second());
    assertThat(List.of(first.status(), second.status(), third.status()))
        .as("three drafts of %s", keys.second())
        .containsOnly(201);

    Reply activated =
        activateAs(
            Activation.PUT,
            UNCONFIGURED_GROUP,
            draftIdOf(second),
            second.header("ETag"),
            keys.second());

    SoftAssertions.assertSoftly(
        soft -> {
          soft.assertThat(idOf(first))
              .as(
                  "the first draft of %s took the id %s that %s holds (the second key's id equals the first's)",
                  keys.second(), active.specId(), keys.first())
              .isNotEqualTo(active.specId());
          soft.assertThat(idOf(second))
              .as("a further draft reuses the first draft's id, not a new suffix")
              .isEqualTo(idOf(first));
          soft.assertThat(idOf(third))
              .as("a third draft reuses the first draft's id, not a new suffix")
              .isEqualTo(idOf(first));
          soft.assertThat(activated.status())
              .as("the activation of the second draft (no 409): %s", activated.shortBody())
              .isEqualTo(200);
          soft.assertThat(idOf(activated)).as("id of the activated draft").isEqualTo(idOf(first));
          soft.assertThat(json(activated).path("version").asText())
              .as("activation keeps the version set at create for %s", keys.second())
              .isEqualTo(json(second).path("version").asText());
          soft.assertThat(json(activated).path("previousActiveSpecification").isMissingNode())
              .as(
                  "the 200 body names no previous ACTIVE specification, but holds %s",
                  json(activated).path("previousActiveSpecification"))
              .isTrue();
          soft.assertThat(imageOf(active.draftId()))
              .as("the row of %s (ACTIVE before) is unchanged", keys.first())
              .isEqualTo(activeBefore);
        });
  }

  // ---- 3. an activation across the two keys ----------------------------------------------------

  @ParameterizedTest(name = "activation by {0}")
  @EnumSource(Activation.class)
  @DisplayName(
      "ID-AC-043: a group bound only to the second key activates its draft and the first key's ACTIVE specification is untouched")
  void anActivationByAGroupBoundOnlyToTheSecondKeyLeavesTheFirstKeyAlone(Activation how) {
    Keys keys = boundPair(how == Activation.PUT ? PUT : PATCH);
    Made first = createAndActivate(FIRST_GROUP, keys.first());
    Reply firstBefore = readById(FIRST_GROUP, first.specId());
    assertThat(firstBefore.status())
        .as("read %s through %s: %s", keys.first(), FIRST_GROUP, firstBefore.shortBody())
        .isEqualTo(200);
    RowImage firstRowBefore = imageOf(first.draftId());
    Reply created = createReply(SECOND_GROUP, keys.second());
    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    String secondDraftId = draftIdOf(created);
    String secondId = idOf(created);
    IntentSpecificationSubscriptionRecord watch = matchAllSubscription();
    try {
      Reply activated =
          activateAs(how, SECOND_GROUP, secondDraftId, created.header("ETag"), keys.second());

      Reply firstAfter = readById(FIRST_GROUP, first.specId());
      Reply secondAfter = readById(SECOND_GROUP, secondId);
      List<String> events = eventsOf(watch);
      SoftAssertions.assertSoftly(
          soft -> {
            soft.assertThat(activated.status())
                .as("the activation by %s: %s", SECOND_GROUP, activated.shortBody())
                .isEqualTo(200);
            soft.assertThat(json(activated).path("previousActiveSpecification").isMissingNode())
                .as(
                    "the 200 body names no previous ACTIVE specification, but holds %s",
                    json(activated).path("previousActiveSpecification"))
                .isTrue();
            soft.assertThat(imageOf(first.draftId()))
                .as(
                    "the row of %s (ACTIVE before) is unchanged: it was retired or rewritten",
                    keys.first())
                .isEqualTo(firstRowBefore);
            soft.assertThat(firstAfter.status())
                .as("%s read through %s", keys.first(), FIRST_GROUP)
                .isEqualTo(200);
            soft.assertThat(json(firstAfter).path("lifecycleStatus").asText())
                .as("lifecycleStatus of %s", keys.first())
                .isEqualTo("ACTIVE");
            soft.assertThat(json(firstAfter).path("version").asText())
                .as("version of %s", keys.first())
                .isEqualTo(first.version());
            soft.assertThat(firstAfter.header("ETag"))
                .as("ETag of %s", keys.first())
                .isEqualTo(firstBefore.header("ETag"));
            soft.assertThat(firstAfter.body())
                .as("body of %s", keys.first())
                .isEqualTo(firstBefore.body());
            soft.assertThat(events)
                .as("the events the activation queued (none may name %s)", keys.first())
                .containsExactly(keys.second() + " ACTIVE");
            soft.assertThat(json(activated).path("version").asText())
                .as("version of the new ACTIVE specification of %s", keys.second())
                .isEqualTo(json(created).path("version").asText());
            soft.assertThat(secondAfter.status())
                .as("%s read through %s", keys.second(), SECOND_GROUP)
                .isEqualTo(200);
            soft.assertThat(json(secondAfter).path("lifecycleStatus").asText())
                .as("lifecycleStatus of %s", keys.second())
                .isEqualTo("ACTIVE");
            soft.assertThat(json(secondAfter).path("version").asText())
                .as("version of %s", keys.second())
                .isEqualTo(json(created).path("version").asText());
            soft.assertThat(secondId)
                .as("the id of %s differs from the id of %s", keys.second(), keys.first())
                .isNotEqualTo(first.specId());
          });
    } finally {
      removeSubscriptionAndEvents(watch);
    }
  }

  // ---- 4. the mirror ---------------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-043: after the second key is ACTIVE, a new draft of the first key keeps its id and its activation retires only the first key's own row")
  void aKeyWithAnActiveRowKeepsItsIdAndItsActivationRetiresOnlyItsOwnRow() {
    Keys keys = boundPair(MIRROR);
    Made first = createAndActivate(FIRST_GROUP, keys.first());
    Made second = createAndActivate(SECOND_GROUP, keys.second());
    RowImage secondBefore = imageOf(second.draftId());

    Reply draft = createReply(FIRST_GROUP, keys.first());

    assertThat(draft.status()).as(draft.shortBody()).isEqualTo(201);
    assertThat(idOf(draft))
        .as(
            "a key with an ACTIVE row keeps its id (the row of %s is %s)",
            keys.first(), imageOf(first.draftId()).status())
        .isEqualTo(first.specId());
    Reply activated =
        activateAs(
            Activation.PUT, FIRST_GROUP, draftIdOf(draft), draft.header("ETag"), keys.first());
    SoftAssertions.assertSoftly(
        soft -> {
          soft.assertThat(activated.status())
              .as("the activation by %s: %s", FIRST_GROUP, activated.shortBody())
              .isEqualTo(200);
          JsonNode previous = json(activated).path("previousActiveSpecification");
          soft.assertThat(previous.path("id").asText())
              .as("the previous ACTIVE specification is the first key's own")
              .isEqualTo(first.specId());
          soft.assertThat(previous.path("version").asText())
              .as("version of the previous ACTIVE specification")
              .isEqualTo(first.version());
          soft.assertThat(json(activated).path("version").asText())
              .as("activation keeps the version set at create for %s", keys.first())
              .isEqualTo(json(draft).path("version").asText());
          soft.assertThat(imageOf(first.draftId()).status())
              .as("the earlier row of %s", keys.first())
              .isEqualTo("RETIRED");
          soft.assertThat(imageOf(second.draftId()))
              .as("the ACTIVE row of %s is unchanged", keys.second())
              .isEqualTo(secondBefore);
        });
  }

  // ---- 5. controls that pass before the fix ----------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-043 control: a key whose plain id no other key holds gets the plain ispec-<slug> id")
  void aKeyWhosePlainIdNoOtherKeyHoldsGetsThePlainId() {
    String key = KEY_PREFIX + shortToken() + ".plain";

    Reply created = createReply(UNCONFIGURED_GROUP, key);

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    assertThat(idOf(created)).isEqualTo("ispec-" + slugOf(key));
  }

  @Test
  @DisplayName("ID-AC-043 control: a key with an ACTIVE row keeps its id on a new draft")
  void aKeyWithAnActiveRowKeepsItsIdOnANewDraft() {
    String key = KEY_PREFIX + shortToken() + "-active";
    Made active = createAndActivate(UNCONFIGURED_GROUP, key);

    Reply draft = createReply(UNCONFIGURED_GROUP, key);

    assertThat(draft.status()).as(draft.shortBody()).isEqualTo(201);
    assertThat(idOf(draft)).isEqualTo(active.specId());
  }

  @Test
  @DisplayName("ID-AC-043 control: a key with only RETIRED rows still gets a new suffixed id")
  void aRetiredOnlyKeyStillGetsANewSuffixedId() {
    String key = KEY_PREFIX + shortToken() + "-retired";
    Made active = createAndActivate(UNCONFIGURED_GROUP, key);
    retireActiveVersionOf(key, devops(), UNCONFIGURED_GROUP);

    Reply draft = createReply(UNCONFIGURED_GROUP, key);

    assertThat(draft.status()).as(draft.shortBody()).isEqualTo(201);
    assertThat(idOf(draft))
        .isNotEqualTo(active.specId())
        .matches("^ispec-" + Pattern.quote(slugOf(key)) + "-[0-9a-f]{8}$");
  }

  @Test
  @DisplayName(
      "ID-AC-016 control: a key with RETIRED and DRAFT rows and no ACTIVE row opens a new major track with its own id, and the next draft joins it")
  // The name is kept for the traceability record; the test asserts that a retired-only key opens a
  // new major track with its own id and the next draft joins it.
  void aKeyWithRetiredAndDraftRowsAndNoActiveRowGetsANewSuffixedIdForEveryDraft() {
    String key = KEY_PREFIX + shortToken() + "-retired-drafts";
    Made active = createAndActivate(UNCONFIGURED_GROUP, key);
    Reply earlier = createReply(UNCONFIGURED_GROUP, key);
    assertThat(earlier.status()).as(earlier.shortBody()).isEqualTo(201);
    assertThat(idOf(earlier))
        .as("a draft made while the key has an ACTIVE row joins that row's track")
        .isEqualTo(active.specId());
    retireActiveVersionOf(key, devops(), UNCONFIGURED_GROUP);
    assertThat(imageOf(active.draftId()).status())
        .as("the row that was ACTIVE")
        .isEqualTo("RETIRED");
    assertThat(imageOf(draftIdOf(earlier)).status()).as("the earlier draft").isEqualTo("DRAFT");
    RowImage earlierBefore = imageOf(draftIdOf(earlier));

    // The track is fully retired (a RETIRED row and no ACTIVE row): a create names a new naasId
    // and the next major (the test fixtures complete a create that sends neither), which opens a
    // new track; the plain id is held by the retired track, so the new track has its own id.
    Reply first = createReply(UNCONFIGURED_GROUP, key);
    Reply second = createReply(UNCONFIGURED_GROUP, key);

    assertThat(List.of(first.status(), second.status()))
        .as("two drafts of %s: %s | %s", key, first.shortBody(), second.shortBody())
        .containsOnly(201);
    String suffixed = "^ispec-" + Pattern.quote(slugOf(key)) + "-[0-9a-f]{8}$";
    SoftAssertions.assertSoftly(
        soft -> {
          soft.assertThat(idOf(first))
              .as("the first draft after the retirement opens a new track with a new id")
              .matches(suffixed)
              .isNotEqualTo(active.specId());
          soft.assertThat(json(first).path("naasMajorVersion").asInt())
              .as("the new track is the next major")
              .isEqualTo(2);
          soft.assertThat(json(first).path("naasId").asText())
              .as("the new track has a new naasId")
              .isNotEqualTo(json(earlier).path("naasId").asText());
          soft.assertThat(idOf(second))
              .as("the next draft joins the new track, it does not open another")
              .isEqualTo(idOf(first));
          soft.assertThat(json(second).path("version").asText())
              .as("the drafts of one track hold different versions")
              .isNotEqualTo(json(first).path("version").asText());
          soft.assertThat(rowsHoldingId(idOf(first)))
              .as("the rows that hold the id of the new track")
              .extracting(IntentSpecificationRecord::getDraftId)
              .containsExactlyInAnyOrder(draftIdOf(first), draftIdOf(second));
          soft.assertThat(imageOf(draftIdOf(earlier)))
              .as("the earlier draft of the retired track is not rewritten")
              .isEqualTo(earlierBefore);
        });
  }

  @Test
  @DisplayName("ID-AC-043 control: a key with only DRAFT rows reuses their id")
  void aKeyWithOnlyDraftsReusesTheirId() {
    String key = KEY_PREFIX + shortToken() + "-drafts";

    Reply first = createReply(UNCONFIGURED_GROUP, key);
    Reply second = createReply(UNCONFIGURED_GROUP, key);

    assertThat(List.of(first.status(), second.status())).containsOnly(201);
    assertThat(idOf(first)).isEqualTo("ispec-" + slugOf(key));
    assertThat(idOf(second)).isEqualTo(idOf(first));
  }

  // ---- 6. rows that already share an id --------------------------------------------------------

  /**
   * Rows of two colliding keys under the one plain id that both keys derived, as the data of a tier
   * that ran before the fix would hold them (seeded with the repository, as {@link
   * GroupSharedIdRows} does for the retire tests, which cover the retire over such rows and stay as
   * they are). The database still allows such rows, and no create rewrites them. A create joins a
   * track of its own specKey, never an id, and a new track never takes an id that a row already
   * holds (ID MS specification 3.8), so a new draft of either key opens a track with a new id and
   * the shared id keeps only the two seeded rows. What an activation over these rows does is not
   * pinned here.
   */
  @Test
  @DisplayName(
      "ID-AC-043: rows that already share an id are not rewritten, and a new draft of either key gets a new id, never the shared one")
  void rowsThatAlreadyShareAnIdAreNotRewritten() {
    Keys keys = freshPair("shared");
    String keyOfActive = keys.first();
    String keyOfDraft = keys.second();
    String specId = "ispec-" + slugOf(keyOfActive);
    GroupSharedIdRows rows = new GroupSharedIdRows(recordRepository);
    try {
      Row active = rows.active(specId, keyOfActive);
      Row draft = rows.draft(specId, keyOfDraft);
      RowImage activeBefore = imageOf(active.draftId());
      RowImage draftBefore = imageOf(draft.draftId());

      Reply newDraftOfActive = createReply(UNCONFIGURED_GROUP, keyOfActive);
      Reply newDraftOfDraft = createReply(UNCONFIGURED_GROUP, keyOfDraft);

      assertThat(List.of(newDraftOfActive.status(), newDraftOfDraft.status()))
          .as("%s | %s", newDraftOfActive.shortBody(), newDraftOfDraft.shortBody())
          .containsOnly(201);
      String suffixed = "^ispec-" + Pattern.quote(slugOf(keyOfActive)) + "-[0-9a-f]{8}$";
      SoftAssertions.assertSoftly(
          soft -> {
            soft.assertThat(idOf(newDraftOfActive))
                .as("a new track never takes an id a row holds")
                .matches(suffixed);
            soft.assertThat(idOf(newDraftOfDraft))
                .as("a new track never takes an id a row holds")
                .matches(suffixed)
                .isNotEqualTo(idOf(newDraftOfActive));
            soft.assertThat(imageOf(active.draftId()))
                .as("the seeded ACTIVE row is not rewritten")
                .isEqualTo(activeBefore);
            soft.assertThat(imageOf(draft.draftId()))
                .as("the seeded DRAFT row is not rewritten")
                .isEqualTo(draftBefore);
            soft.assertThat(rowsHoldingId(specId))
                .as("the shared id keeps only the two seeded rows")
                .extracting(IntentSpecificationRecord::getDraftId)
                .containsExactlyInAnyOrder(active.draftId(), draft.draftId());
          });
    } finally {
      rows.deleteAll();
    }
  }

  // ---- 7. the length limit ---------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-043 control: a key at the activation length limit with only RETIRED rows gets a suffixed id and a draft id that fit the columns")
  void aRetiredOnlyKeyAtTheLifecycleLengthLimitGetsASuffixedIdThatFits() {
    String key = pairWithSlugLength(LIFECYCLE_LIMIT_SLUG_LENGTH).first();
    assertThat(slugOf(key)).hasSize(LIFECYCLE_LIMIT_SLUG_LENGTH);
    Made active = createAndActivate(UNCONFIGURED_GROUP, key);
    retireActiveVersionOf(key, devops(), UNCONFIGURED_GROUP);

    Reply draft = createReply(UNCONFIGURED_GROUP, key);

    assertThat(draft.status()).as(draft.shortBody()).isEqualTo(201);
    assertAnIdAndADraftIdThatFit(draft, active.specId());
  }

  @Test
  @DisplayName(
      "ID-AC-043: a colliding key at the create length limit gets a suffixed id and a draft id that fit the columns, and the create succeeds")
  void aCollidingKeyAtTheCreateLengthLimitGetsASuffixedIdThatFits() {
    Keys keys = pairWithSlugLength(CREATE_LIMIT_SLUG_LENGTH);
    assertThat(slugOf(keys.first())).hasSize(CREATE_LIMIT_SLUG_LENGTH);
    assertThat(slugOf(keys.second())).isEqualTo(slugOf(keys.first()));
    Reply holder = createReply(UNCONFIGURED_GROUP, keys.first());
    assertThat(holder.status()).as(holder.shortBody()).isEqualTo(201);

    Reply draft = createReply(UNCONFIGURED_GROUP, keys.second());

    assertThat(draft.status()).as(draft.shortBody()).isEqualTo(201);
    assertAnIdAndADraftIdThatFit(draft, idOf(holder));
    Reply read =
        get(DRAFT_ROUTE + draftIdOf(draft), Request.with(devops()).group(UNCONFIGURED_GROUP));
    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    assertThat(idOf(read)).isEqualTo(idOf(draft));
  }

  @Test
  @DisplayName(
      "ID-AC-043: a colliding key at the activation length limit gets a suffixed id that fits, and its draft activates")
  void aCollidingKeyAtTheLifecycleLengthLimitGetsASuffixedIdThatFitsAndActivates() {
    Keys keys = pairWithSlugLength(LIFECYCLE_LIMIT_SLUG_LENGTH);
    assertThat(slugOf(keys.first())).hasSize(LIFECYCLE_LIMIT_SLUG_LENGTH);
    assertThat(slugOf(keys.second())).isEqualTo(slugOf(keys.first()));
    Made active = createAndActivate(UNCONFIGURED_GROUP, keys.first());

    Reply draft = createReply(UNCONFIGURED_GROUP, keys.second());

    assertThat(draft.status()).as(draft.shortBody()).isEqualTo(201);
    assertAnIdAndADraftIdThatFit(draft, active.specId());
    Reply activated =
        activateAs(
            Activation.PUT,
            UNCONFIGURED_GROUP,
            draftIdOf(draft),
            draft.header("ETag"),
            keys.second());
    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    assertThat(json(activated).path("href").asText()).contains("/" + idOf(draft) + "?version=");
    Reply read = readById(UNCONFIGURED_GROUP, idOf(draft));
    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
  }

  /**
   * The new draft has an id other than {@code otherId}, in the suffixed form, within the columns.
   */
  private void assertAnIdAndADraftIdThatFit(Reply draft, String otherId) {
    String id = idOf(draft);
    String draftId = draftIdOf(draft);
    String slug = slugOf(json(draft).path("specKey").asText());
    SoftAssertions.assertSoftly(
        soft -> {
          soft.assertThat(id).as("the second key's id equals the first's").isNotEqualTo(otherId);
          soft.assertThat(id)
              .as("the id")
              .matches("^ispec-" + Pattern.quote(slug) + "-[0-9a-f]{8}$");
          soft.assertThat(id.length())
              .as("length of the id (spec_id)")
              .isLessThanOrEqualTo(ID_COLUMN_LENGTH);
          soft.assertThat(draftId.length())
              .as("length of the draft id (draft_id)")
              .isLessThanOrEqualTo(ID_COLUMN_LENGTH);
          soft.assertThat(json(draft).path("href").asText())
              .as("href")
              .isEqualTo(DRAFT_ROUTE + draftId);
          soft.assertThat(draft.header("Location")).as("Location").endsWith(DRAFT_ROUTE + draftId);
        });
  }

  // ---- 8. two colliding first drafts at the same moment -----------------------------------------

  @Test
  @DisplayName(
      "ID-AC-043 (race, best effort): two first drafts of colliding keys created at the same moment never end on one id")
  void twoCollidingFirstDraftsCreatedAtTheSameMomentNeverShareAnId() throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    List<String> failures = new ArrayList<>();
    try {
      for (int iteration = 0; iteration < RACE_ITERATIONS; iteration++) {
        Keys keys = freshPair("race" + iteration);
        CyclicBarrier together = new CyclicBarrier(2);
        Future<Reply> first = pool.submit(() -> createOnTheBarrier(together, keys.first()));
        Future<Reply> second = pool.submit(() -> createOnTheBarrier(together, keys.second()));
        Reply firstReply = first.get(60, TimeUnit.SECONDS);
        Reply secondReply = second.get(60, TimeUnit.SECONDS);
        if (firstReply.status() != 201 || secondReply.status() != 201) {
          failures.add(
              "iteration %d: statuses %d and %d (%s | %s)"
                  .formatted(
                      iteration,
                      firstReply.status(),
                      secondReply.status(),
                      firstReply.shortBody(),
                      secondReply.shortBody()));
          continue;
        }
        List<String> shared = idsHeldByBothKeys(keys);
        if (!shared.isEmpty() || idOf(firstReply).equals(idOf(secondReply))) {
          failures.add(
              "iteration %d: %s and %s both hold %s"
                  .formatted(iteration, keys.first(), keys.second(), shared));
        }
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(failures)
        .as(
            "iterations (of %d) in which two keys ended on one id after two first drafts at the same moment",
            RACE_ITERATIONS)
        .isEmpty();
  }

  private Reply createOnTheBarrier(CyclicBarrier together, String specKey) throws Exception {
    together.await(30, TimeUnit.SECONDS);
    return createReply(UNCONFIGURED_GROUP, specKey);
  }
}
