package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupBindingObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows.Row;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
 * A retire judges every row of the id it names, under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.12 and 3.8; capability {@code
 * id-ms-group-binding}, requirement "Observe computes the binding and changes nothing"; ID-AC-033;
 * ADR-021 11.5). The application runs with the {@code mode-observe} rules: {@code g2} ({@code
 * devops}) is bound to {@code campus-wifi}; the key of {@code g1} and an unlisted key are outside
 * its list.
 *
 * <p>The rows of one id carry different keys; they are put in the table through the repository, so
 * the tests do not depend on how ids are made. A retire that carries {@code If-Match} takes no
 * plain read of the keys under {@code observe}: the keys of the rows it has locked are the only
 * evidence, so the would-be hide of any of them must be recorded before the {@code 404} or {@code
 * 409} decision. The answer is always the one the request had before group authorisation.
 */
class GroupBindingRetireSharedIdObserveFunctionalTest
    extends GroupBindingObserveFunctionalTestBase {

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

  private Reply retireAs(String group, String specId, String ifMatch) {
    Request request = Request.with(devops()).group(group);
    if (ifMatch != null) {
      request.ifMatch(ifMatch);
    }
    return send(HttpMethod.DELETE, SPEC_BASE + "/" + specId, request);
  }

  private Reply retire(String specId, String ifMatch) {
    return retireAs(GROUP_TWO, specId, ifMatch);
  }

  /** What a request must not change: every row of the id, and the outbox. */
  private record World(List<RowState> rowStates, long outbox) {}

  private World worldOf(Row... seeded) {
    List<RowState> states = new ArrayList<>();
    for (Row row : seeded) {
      states.add(stateOfDraft(row.draftId()));
    }
    return new World(states, outboxRepository.count());
  }

  /** The keys that the group's list does not hold: another group's key and an unlisted one. */
  static Stream<String> hiddenKeys() {
    return Stream.of(KEY_OF_GROUP_ONE, UNBOUND_KEY);
  }

  private static String unknownSpecId() {
    return "ispec-unknown-" + UUID.randomUUID().toString().substring(0, 8);
  }

  private void assertNoPlainReadOfTheKeys(Reply reply) {
    List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
    assertThat(calls)
        .as("the keys come from the locked rows, not from a plain read, in %s", calls)
        .contains("findAllBySpecIdForUpdate")
        .noneMatch(name -> name.startsWith("findSpecKeys"));
  }

  // ---- an id whose only rows are drafts of a key outside the list -------------------------------

  @ParameterizedTest(name = "drafts of {0}")
  @MethodSource("hiddenKeys")
  @DisplayName(
      "Observe retire: a stale If-Match on an id held only by drafts of a hidden key is 409 as before, with a would-be hide")
  void aStaleIfMatchOnDraftsOfAHiddenKeyIs409WithAWouldBeHide(String hiddenKey) {
    String specId = GroupSharedIdRows.newSpecId();
    Row draft = rows.draft(specId, hiddenKey);
    String referenceId = GroupSharedIdRows.newSpecId();
    rows.draft(referenceId, hiddenKey);
    World before = worldOf(draft);

    Reply reply = retire(specId, STALE);
    Reply reference = retireAs(UNCONFIGURED_GROUP, referenceId, STALE);

    assertThat(reference.status()).as(reference.shortBody()).isEqualTo(409);
    assertThat(snapshot(reply, specId))
        .as("the answer of a group the binding does not reach: %s", reference.shortBody())
        .isEqualTo(snapshot(reference, referenceId));
    assertThat(json(reply).path("code").asText()).isEqualTo("INVALID_LIFECYCLE_TRANSITION");
    assertThat(json(reply).path("reason").asText())
        .isEqualTo("INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED");
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision("OBSERVE_HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey()).as("the hidden key").isEqualTo(hiddenKey);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_HIDE")
        .containsEntry("reasonCode", "NOT_BOUND")
        .containsEntry("specKey", hiddenKey)
        .containsEntry("operationReason", "INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED")
        .containsEntry("status", "409");
    assertNoPlainReadOfTheKeys(reply);
    assertThat(worldOf(draft)).as("nothing is changed").isEqualTo(before);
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
      "Observe retire: a valid If-Match on an id that also holds a row of a hidden key retires as before, with a would-be hide")
  void aValidIfMatchOnAnIdThatAlsoHoldsAHiddenKeyRetiresWithAWouldBeHide(
      String hiddenKey, ActiveRow which) {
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
    String referenceId = GroupSharedIdRows.newSpecId();
    Row referenceActive = rows.active(referenceId, KEY_OF_GROUP_TWO);
    rows.draft(referenceId, hiddenKey);
    RowState otherBefore = stateOfDraft(other.draftId());

    Reply reply = retire(specId, active.ifMatch());
    Reply reference = retireAs(UNCONFIGURED_GROUP, referenceId, referenceActive.ifMatch());

    assertThat(reference.status()).as(reference.shortBody()).isEqualTo(204);
    assertThat(snapshot(reply, specId))
        .as("the answer of a group the binding does not reach")
        .isEqualTo(snapshot(reference, referenceId));
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(204);
    assertThat(stateOfDraft(active.draftId()).lifecycleStatus())
        .as("the active row is retired, as before")
        .isEqualTo(SpecificationLifecycleStatus.RETIRED.name());
    assertThat(stateOfDraft(other.draftId()))
        .as("the other row is untouched")
        .isEqualTo(otherBefore);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .operation("RETIRE_ACTIVE_SPECIFICATION")
        .result("SUCCESS")
        .decision("OBSERVE_HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_HIDE")
        .containsEntry("reasonCode", "NOT_BOUND")
        .containsEntry("specKey", hiddenKey)
        .containsEntry("operationReason", "SPECIFICATION_RETIRED")
        .containsEntry("status", "204");
    assertNoPlainReadOfTheKeys(reply);
  }

  // ---- the negative half: the group's own rows, and an id no row holds --------------------------

  @ParameterizedTest(name = "If-Match {0}")
  @EnumSource(IfMatch.class)
  @DisplayName(
      "Observe retire: an id held only by drafts of the group's own key is 409 as before, recorded as an allow with the own key")
  void anIdHeldOnlyByDraftsOfTheOwnKeyIs409WithAnAllow(IfMatch mode) {
    String specId = GroupSharedIdRows.newSpecId();
    Row draft = rows.draft(specId, KEY_OF_GROUP_TWO);
    String ifMatch = mode == IfMatch.STALE ? STALE : draft.ifMatch();
    World before = worldOf(draft);

    Reply reply = retire(specId, ifMatch);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(409);
    assertThat(json(reply).path("code").asText()).isEqualTo("INVALID_LIFECYCLE_TRANSITION");
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision("OBSERVE_ALLOW")
        .reason("INTENT_SPECIFICATION_RETIREMENT_NOT_ALLOWED")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey()).isEqualTo(KEY_OF_GROUP_TWO);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_ALLOW")
        .containsEntry("specKey", KEY_OF_GROUP_TWO);
    assertThat(worldOf(draft)).as("nothing is changed").isEqualTo(before);
  }

  private enum IfMatch {
    STALE,
    CURRENT
  }

  @Test
  @DisplayName(
      "Observe retire: an id shared by an active row and a draft of the group's own key is retired with an allow")
  void anIdSharedByRowsOfTheOwnKeyIsRetiredWithAnAllow() {
    String specId = GroupSharedIdRows.newSpecId();
    Row active = rows.active(specId, KEY_OF_GROUP_TWO);
    rows.draft(specId, KEY_OF_GROUP_TWO);

    Reply reply = retire(specId, active.ifMatch());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(204);
    assertThat(stateOfDraft(active.draftId()).lifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.RETIRED.name());
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .operation("RETIRE_ACTIVE_SPECIFICATION")
        .result("SUCCESS")
        .decision("OBSERVE_ALLOW")
        .reason("SPECIFICATION_RETIRED")
        .group(GROUP_TWO);
    assertThat(record.getSpecKey()).isEqualTo(KEY_OF_GROUP_TWO);
  }

  @ParameterizedTest(name = "If-Match {0}")
  @EnumSource(IfMatch.class)
  @DisplayName(
      "Observe retire: an id that no row holds is 404 with one OBSERVE_ALLOW record, the operation's reason and no key")
  void anIdThatNoRowHoldsIsAnObserveAllowWithNoKey(IfMatch mode) {
    Reply reply = retire(unknownSpecId(), mode == IfMatch.STALE ? STALE : "\"any-etag\"");

    assertAnIdNoRowHoldsIsAnAllowWithNoKey(reply, GROUP_TWO, "OBSERVE_ALLOW", FIXTURE.sha256());
  }
}
