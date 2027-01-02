package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows.Row;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

/**
 * A retire judges every row of the id it names, under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.9 and 3.8; capability {@code
 * id-ms-group-binding}, requirement "An existing specification outside the group's keys is hidden";
 * ID-AC-029; ADR-021 11.1 step 9 and 11.3). The application runs with the {@code mode-enforce}
 * rules: {@code g2} ({@code devops}) is bound to {@code campus-wifi}; the key of {@code g1} and an
 * unlisted key are outside its list.
 *
 * <p>Two keys can slugify to one id, so the rows of one id can carry different keys. These tests
 * put such rows in the table through the repository, so they do not depend on how ids are made: a
 * retire of an id with any row of a key outside the group's list is answered as an unknown id,
 * field by field, before {@code 409} and {@code 412}, and changes nothing. The retire checks the
 * keys of all the rows it has locked, so a row added to the id after the plain read of its keys is
 * judged too.
 */
class GroupBindingRetireSharedIdEnforceFunctionalTest
    extends GroupBindingEnforceFunctionalTestBase {

  private static final String STALE = "\"stale-etag\"";

  private GroupSharedIdRows rows;

  @BeforeEach
  void openSharedIdRows() {
    rows = new GroupSharedIdRows(recordRepository);
  }

  @AfterEach
  void removeSharedIdRows() {
    rows.deleteAll();
  }

  private Reply retire(String specId, String ifMatch) {
    Request request = Request.with(devops()).group(GROUP_TWO);
    if (ifMatch != null) {
      request.ifMatch(ifMatch);
    }
    return send(HttpMethod.DELETE, SPEC_BASE + "/" + specId, request);
  }

  private static String unknownSpecId() {
    return "ispec-unknown-" + UUID.randomUUID().toString().substring(0, 8);
  }

  /** What a request must not change: every row of the id, and the specification and outbox rows. */
  private record World(List<RowState> rowStates, long specifications, long outbox) {}

  private World worldOf(Row... seeded) {
    List<RowState> states = new ArrayList<>();
    for (Row row : seeded) {
      states.add(stateOfDraft(row.draftId()));
    }
    return new World(states, recordRepository.count(), outboxRepository.count());
  }

  /** The keys that the group's list does not hold: another group's key and an unlisted one. */
  static Stream<String> hiddenKeys() {
    return Stream.of(KEY_OF_GROUP_ONE, UNBOUND_KEY);
  }

  private enum IfMatch {
    STALE,
    CURRENT
  }

  static Stream<Arguments> hiddenKeysAndIfMatch() {
    return hiddenKeys()
        .flatMap(key -> Stream.of(IfMatch.values()).map(mode -> Arguments.of(key, mode)));
  }

  /**
   * The answer to a retire of {@code row}'s id is the answer to the same retire of an id that no
   * row holds, field by field, and the record is the hide of {@code hiddenKey}.
   */
  private void assertAnsweredAsAnUnknownId(
      Reply hidden, Row row, String hiddenKey, String ifMatch) {
    String unknownId = unknownSpecId();
    Reply unknown = retire(unknownId, ifMatch);
    assertThat(unknown.status()).as("the unknown id: %s", unknown.shortBody()).isEqualTo(404);
    Snapshot unknownAnswer = snapshot(unknown, unknownId);
    Snapshot hiddenAnswer = snapshot(hidden, row.specId());
    assertThat(hiddenAnswer)
        .as(
            "the hidden answer (%s) against the unknown one (%s)",
            hidden.shortBody(), unknown.shortBody())
        .isEqualTo(unknownAnswer);
    assertThat(hiddenAnswer.carriesNoValidator())
        .as("neither ETag, Location, Content-Location nor Last-Modified")
        .isTrue();
    assertThat(json(hidden).path("code").asText()).isEqualTo("RESOURCE_NOT_FOUND");
    assertThat(json(hidden).path("reason").asText()).isEqualTo("INTENT_SPECIFICATION_NOT_FOUND");
    IdMsAuditRecord record = awaitOnlyRowFor(hidden);
    check(record)
        .result("FAILURE")
        .decision("HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey()).as("the key the binding was evaluated on").isEqualTo(hiddenKey);
    assertThat(awaitDecisionPairs(hidden))
        .containsEntry("decision", "HIDE")
        .containsEntry("reasonCode", "NOT_BOUND")
        .containsEntry("specKey", hiddenKey);
  }

  // ---- an id whose only rows are drafts of a key outside the list -------------------------------

  @ParameterizedTest(name = "drafts of {0}, If-Match {1}")
  @MethodSource("hiddenKeysAndIfMatch")
  @DisplayName(
      "Retire of a shared id: an id held only by drafts of a hidden key is answered as an unknown id, before 409 and 412")
  void anIdHeldOnlyByDraftsOfAHiddenKeyIsAnsweredAsAnUnknownId(String hiddenKey, IfMatch mode) {
    String specId = GroupSharedIdRows.newSpecId();
    Row draft = rows.draft(specId, hiddenKey);
    Row secondDraft = rows.draft(specId, hiddenKey);
    String ifMatch = mode == IfMatch.STALE ? STALE : draft.ifMatch();
    World before = worldOf(draft, secondDraft);

    Reply hidden = retire(specId, ifMatch);

    assertAnsweredAsAnUnknownId(hidden, draft, hiddenKey, ifMatch);
    assertThat(worldOf(draft, secondDraft)).as("nothing is changed").isEqualTo(before);
  }

  // ---- an id shared by a visible active row and a row of a hidden key ---------------------------

  private enum ActiveRow {
    OWN_KEY,
    HIDDEN_KEY
  }

  static Stream<Arguments> hiddenKeysAndActiveRows() {
    return hiddenKeys()
        .flatMap(key -> Stream.of(ActiveRow.values()).map(which -> Arguments.of(key, which)));
  }

  @ParameterizedTest(name = "hidden key {0}, active row of the {1}")
  @MethodSource("hiddenKeysAndActiveRows")
  @DisplayName(
      "Retire of a shared id: an id that also holds a row of a hidden key is answered as an unknown id")
  void anIdThatAlsoHoldsARowOfAHiddenKeyIsAnsweredAsAnUnknownId(String hiddenKey, ActiveRow which) {
    String specId = GroupSharedIdRows.newSpecId();
    Row active;
    Row other;
    if (which == ActiveRow.OWN_KEY) {
      active = rows.active(specId, KEY_OF_GROUP_TWO);
      other = rows.draft(specId, hiddenKey);
    } else {
      active = rows.active(specId, hiddenKey);
      other = rows.draft(specId, KEY_OF_GROUP_TWO);
    }
    World before = worldOf(active, other);

    Reply hidden = retire(specId, active.ifMatch());

    assertAnsweredAsAnUnknownId(hidden, active, hiddenKey, active.ifMatch());
    assertThat(worldOf(active, other)).as("nothing is changed").isEqualTo(before);
    assertThat(recordRepository.findByDraftId(active.draftId()).orElseThrow().getLifecycleStatus())
        .as("the active row is not retired")
        .isEqualTo(SpecificationLifecycleStatus.ACTIVE);
  }

  // ---- a row added to the id after the plain read of its keys -----------------------------------

  @ParameterizedTest(name = "a draft of {0} is added after the plain read")
  @MethodSource("hiddenKeys")
  @DisplayName(
      "Retire of a shared id: a row of a hidden key added after the plain read is judged under the locks")
  void aRowOfAHiddenKeyAddedAfterThePlainReadIsJudgedUnderTheLocks(String hiddenKey) {
    String specId = GroupSharedIdRows.newSpecId();
    Row active = rows.active(specId, KEY_OF_GROUP_TWO);
    Request request = Request.with(devops()).group(GROUP_TWO).ifMatch(active.ifMatch());
    AtomicReference<Row> added = new AtomicReference<>();
    GroupRepositoryProbe.afterKeyRead(
        request.correlationId(),
        () -> added.set(rows.draftInAnotherTransaction(specId, hiddenKey)));
    World before = worldOf(active);

    Reply hidden = send(HttpMethod.DELETE, SPEC_BASE + "/" + specId, request);

    assertThat(added.get())
        .as("the other transaction added its row after the plain read")
        .isNotNull();
    assertThat(recordRepository.findByDraftId(added.get().draftId()))
        .as("the added row is in the table")
        .isPresent();
    List<String> calls = GroupRepositoryProbe.calls(hidden.correlationId());
    assertThat(calls)
        .as("the keys were read first, then the rows were locked, in %s", calls)
        .containsSubsequence("findSpecKeysBySpecId", "findAllBySpecIdForUpdate");
    assertAnsweredAsAnUnknownId(hidden, active, hiddenKey, active.ifMatch());
    World after = worldOf(active);
    assertThat(after.rowStates())
        .as("the row of the id is not changed")
        .isEqualTo(before.rowStates());
    assertThat(after.outbox()).as("no event").isEqualTo(before.outbox());
    assertThat(after.specifications())
        .as("only the row the other transaction added")
        .isEqualTo(before.specifications() + 1);
    assertThat(recordRepository.findByDraftId(active.draftId()).orElseThrow().getLifecycleStatus())
        .as("the active row is not retired")
        .isEqualTo(SpecificationLifecycleStatus.ACTIVE);
  }

  // ---- the negative half: the group's own rows, and an id no row holds --------------------------

  @ParameterizedTest(name = "If-Match {0}")
  @EnumSource(IfMatch.class)
  @DisplayName(
      "Retire of a shared id: an id held only by drafts of the group's own key is still 409, recorded as an allow with the own key")
  void anIdHeldOnlyByDraftsOfTheOwnKeyIsStill409(IfMatch mode) {
    String specId = GroupSharedIdRows.newSpecId();
    Row draft = rows.draft(specId, KEY_OF_GROUP_TWO);
    String ifMatch = mode == IfMatch.STALE ? STALE : draft.ifMatch();
    World before = worldOf(draft);

    Reply reply = retire(specId, ifMatch);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(409);
    assertThat(json(reply).path("code").asText()).isEqualTo("INVALID_LIFECYCLE_TRANSITION");
    assertThat(json(reply).path("reason").asText())
        .isEqualTo("INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED");
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision("ALLOW")
        .reason("INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey()).isEqualTo(KEY_OF_GROUP_TWO);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "ALLOW")
        .containsEntry("specKey", KEY_OF_GROUP_TWO);
    assertThat(worldOf(draft)).as("nothing is changed").isEqualTo(before);
  }

  @Test
  @DisplayName(
      "Retire of a shared id: an id shared by an active row and a draft of the group's own key is retired as before")
  void anIdSharedByRowsOfTheOwnKeyIsRetiredAsBefore() {
    String specId = GroupSharedIdRows.newSpecId();
    Row active = rows.active(specId, KEY_OF_GROUP_TWO);
    Row draft = rows.draft(specId, KEY_OF_GROUP_TWO);

    Reply reply = retire(specId, active.ifMatch());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(204);
    assertThat(recordRepository.findByDraftId(active.draftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.RETIRED);
    assertThat(recordRepository.findByDraftId(draft.draftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .operation("RETIRE_ACTIVE_SPECIFICATION")
        .result("SUCCESS")
        .decision("ALLOW")
        .group(GROUP_TWO);
    assertThat(record.getSpecKey()).isEqualTo(KEY_OF_GROUP_TWO);
  }

  @ParameterizedTest(name = "If-Match {0}")
  @EnumSource(IfMatch.class)
  @DisplayName(
      "Retire of a shared id: an id that no row holds is 404 with one ALLOW record, the operation's reason and no key")
  void anIdThatNoRowHoldsIsAnAllowWithNoKey(IfMatch mode) {
    Reply reply = retire(unknownSpecId(), mode == IfMatch.STALE ? STALE : "\"any-etag\"");

    assertAnIdNoRowHoldsIsAnAllowWithNoKey(reply, GROUP_TWO, "ALLOW", FIXTURE.sha256());
  }
}
