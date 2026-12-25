package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * The binding under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.12, the observe part of task 2.7, and the
 * binding cases of task 2.14 (answer 6); capability {@code id-ms-group-binding}, requirement
 * "Observe computes the binding and changes nothing"; ID-AC-033; ADR-021 11.5). The application
 * runs with the {@code mode-observe} rules: {@code g1} is bound to {@code hospital-slice}, {@code
 * g2} to {@code campus-wifi}.
 *
 * <p>Every response is the one before this change; the would-be decision is one {@code OBSERVE_}
 * record, with the group reason in the reason column and the operation's own reason and result in
 * the structured log line. On the routes that answer {@code 428} before they read the row, the key
 * is read by one plain read that takes no lock (answer 7), and a failing read changes nothing; for
 * an activation {@code PUT} or {@code PATCH} that plain read comes after the activation-scope lock
 * and before the {@code 428}, so that nothing runs after it (design D, "Existing rows"). An id that
 * no row holds hides nothing: its record is an {@code OBSERVE_ALLOW} with the operation's own
 * reason and no key.
 */
class GroupBindingObserveFunctionalTest extends GroupBindingObserveFunctionalTestBase {

  @Autowired private GroupAuthorizationStatus status;

  private static String tokenOf(String group) {
    return GROUP_ONE.equals(group) ? busops() : devops();
  }

  private Reply createAs(String group, String body) {
    return post(SPEC_BASE, Request.with(tokenOf(group)).group(group).body(body));
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  // ---- an unbound create ----------------------------------------------------------------------

  static Stream<Arguments> unboundCreates() {
    return Stream.of(
        Arguments.of(GROUP_ONE, UNBOUND_KEY),
        Arguments.of(GROUP_TWO, UNBOUND_KEY),
        Arguments.of(GROUP_ONE, KEY_OF_GROUP_TWO));
  }

  @ParameterizedTest(name = "{0} creates {1}")
  @MethodSource("unboundCreates")
  @DisplayName(
      "Observe binding: an unbound create is created as before and audited as the would-be denial")
  void anUnboundCreateIsCreatedAsBeforeAndAuditedAsAWouldBeDenial(String group, String key) {
    long records = recordRepository.count();

    Reply reply = createAs(group, GroupAuthorizationFixtures.createBody(key));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(reply.header("ETag")).isNotNull();
    assertThat(reply.header("Location")).isNotNull();
    assertThat(recordRepository.count()).as("the specification is created").isEqualTo(records + 1);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .operation("CREATE_SPECIFICATION")
        .result("SUCCESS")
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .grantSource("group")
        .group(group)
        .policyVersion(FIXTURE.sha256());
    assertThat(row.getSpecKey()).isEqualTo(key);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_DENY")
        .containsEntry("reasonCode", "GROUP_NOT_AUTHORIZED")
        .containsEntry("operationReason", "SPECIFICATION_CREATED")
        .containsEntry("status", "201")
        .containsEntry("specKey", key);
  }

  @Test
  @DisplayName(
      "Observe binding: a bound create is audited as an allow, with the operation's reason")
  void aBoundCreateIsAuditedAsAnAllow() {
    Reply reply = createAs(GROUP_ONE, GroupAuthorizationFixtures.createBody(KEY_OF_GROUP_ONE));

    assertThat(reply.status()).isEqualTo(201);
    check(awaitOnlyRowFor(reply))
        .decision("OBSERVE_ALLOW")
        .reason("SPECIFICATION_CREATED")
        .result("SUCCESS");
  }

  @Test
  @DisplayName(
      "Observe binding: an unbound create that then fails validation has one row, the group reason, and the 422 in the log")
  void anUnboundCreateThatFailsValidationKeepsTheGroupReasonInTheRow() {
    String invalid = "{\"specKey\": \"" + UNBOUND_KEY + "\", \"name\": \"\"}";
    String invalidBound = "{\"specKey\": \"" + KEY_OF_GROUP_ONE + "\", \"name\": \"\"}";

    Reply unbound = createAs(GROUP_ONE, invalid);
    Reply bound = createAs(GROUP_ONE, invalidBound);

    assertThat(unbound.status()).as(unbound.shortBody()).isEqualTo(422);
    assertThat(json(unbound).path("reason").asText()).isEqualTo("VALIDATION_FAILED");
    check(awaitOnlyRowFor(unbound))
        .result("FAILURE")
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED");
    assertThat(awaitDecisionPairs(unbound))
        .containsEntry("operationReason", "VALIDATION_FAILED")
        .containsEntry("status", "422");
    // The negative half: with a bound key there is no group reason, so the row keeps the
    // operation's own reason, as today.
    assertThat(bound.status()).isEqualTo(422);
    check(awaitOnlyRowFor(bound))
        .result("FAILURE")
        .decision("OBSERVE_ALLOW")
        .reason("VALIDATION_FAILED");
  }

  // ---- a hidden retrieve -----------------------------------------------------------------------

  private enum Retrieve {
    BY_ID,
    BY_ID_AND_VERSION,
    BY_DRAFT_ID
  }

  private String pathOf(Retrieve retrieve, Seeded row) {
    return switch (retrieve) {
      case BY_ID -> SPEC_BASE + "/" + row.specId();
      case BY_ID_AND_VERSION -> SPEC_BASE + "/" + row.specId() + "?version=" + row.version();
      case BY_DRAFT_ID -> SPEC_BASE + "/draft/" + row.draftId();
    };
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Retrieve.class)
  @DisplayName(
      "Observe binding: a hidden retrieve is served as before and audited as the would-be hide")
  void aHiddenRetrieveIsServedAsBeforeAndAuditedAsAWouldBeHide(Retrieve retrieve) {
    Seeded row = seedActive(KEY_OF_GROUP_TWO, markerName("observe-hidden"));
    String path = pathOf(retrieve, row);
    Reply reference = get(path, Request.with(devops()).group(UNCONFIGURED_GROUP));

    Reply reply = get(path, Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).isEqualTo(reference.body());
    assertThat(reply.header("ETag")).isNotNull().isEqualTo(reference.header("ETag"));
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("SUCCESS")
        .decision("OBSERVE_HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(GROUP_ONE)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey()).isEqualTo(KEY_OF_GROUP_TWO);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_HIDE")
        .containsEntry("reasonCode", "NOT_BOUND")
        .containsEntry("specKey", KEY_OF_GROUP_TWO);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Retrieve.class)
  @DisplayName("Observe binding: a bound retrieve is audited as an allow with the evaluated key")
  void aBoundRetrieveIsAuditedAsAnAllowWithTheEvaluatedKey(Retrieve retrieve) {
    Seeded row = seedActive(KEY_OF_GROUP_ONE, markerName("observe-bound"));

    Reply reply = get(pathOf(retrieve, row), Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record).decision("OBSERVE_ALLOW").group(GROUP_ONE);
    assertThat(record.getSpecKey()).isEqualTo(KEY_OF_GROUP_ONE);
  }

  // ---- a filtered list -------------------------------------------------------------------------

  private void seedRowsOf(String name) {
    for (int i = 0; i < 3; i++) {
      seedDraft(KEY_OF_GROUP_ONE, name);
    }
    for (int i = 0; i < 2; i++) {
      seedDraft(KEY_OF_GROUP_TWO, name);
    }
    seedDraft(UNBOUND_KEY, name);
  }

  static Stream<Arguments> listers() {
    return Stream.of(Arguments.of(GROUP_ONE, "3"), Arguments.of(GROUP_TWO, "2"));
  }

  @ParameterizedTest(name = "{0} would see {1} rows")
  @MethodSource("listers")
  @DisplayName(
      "Observe binding: a list is unfiltered and cached as before, with one record and the would-be visible count in the log")
  void aListIsUnfilteredAsBeforeWithTheWouldBeVisibleCountInTheLog(String group, String visible) {
    String name = markerName("observe-list");
    seedRowsOf(name);
    String path = SPEC_BASE + "?offset=0&limit=20&name=" + name;
    Reply reference = get(path, Request.with(devops()).group(UNCONFIGURED_GROUP));
    redis().reset();

    Reply reply = get(path, Request.with(tokenOf(group)).group(group));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).as("unfiltered").hasSize(6);
    assertThat(reply.header("X-Total-Count")).isEqualTo("6");
    assertThat(reply.body()).isEqualTo(reference.body());
    assertThat(reply.header("ETag")).isEqualTo(reference.header("ETag"));
    assertThat(listCacheKeys()).as("the unfiltered list is cached, as before").isNotEmpty();
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    assertThat(record.getDecision())
        .as("a list is answered 200, so it is an allow, not a would-be hide or denial")
        .isEqualTo("OBSERVE_ALLOW");
    assertThat(record.getSpecKey()).as("the record carries no hidden row").isNull();
    Map<String, String> pairs = awaitDecisionPairs(reply);
    assertThat(pairs)
        .as("the decision and the would-be visible count of the list are in the line: %s", pairs)
        .containsEntry("decision", "OBSERVE_ALLOW")
        .containsEntry("visibleCount", visible);
    assertThat(pairs.values())
        .as("no hidden key is named in the log line")
        .noneMatch(value -> value.contains(UNBOUND_KEY));
  }

  static Stream<Arguments> pagedListers() {
    return Stream.of(Arguments.of(GROUP_ONE, 2, 3), Arguments.of(GROUP_TWO, 1, 2));
  }

  @ParameterizedTest(name = "{0} reads pages of {1}: {2} rows would be visible")
  @MethodSource("pagedListers")
  @DisplayName(
      "Observe binding: the visible count of every page is the would-be total, while the response stays unfiltered")
  void theVisibleCountOfEveryPageIsTheWouldBeTotal(String group, int limit, int visible) {
    String name = markerName("observe-list-page");
    seedRowsOf(name);
    String ownKey = GROUP_ONE.equals(group) ? KEY_OF_GROUP_ONE : KEY_OF_GROUP_TWO;
    redis().reset();

    int rowsOfTheGroup = 0;
    // Every page of the unfiltered list, and the pages past its end.
    for (int offset = 0; offset <= 6 + limit; offset += limit) {
      Reply page =
          get(
              SPEC_BASE + "?offset=" + offset + "&limit=" + limit + "&name=" + name,
              Request.with(tokenOf(group)).group(group));

      assertThat(page.status()).as(page.shortBody()).isEqualTo(200);
      rowsOfTheGroup += (int) keysOf(page).stream().filter(ownKey::equals).count();
      assertThat(page.header("X-Total-Count"))
          .as("the response is unfiltered: its total is every row, as before")
          .isEqualTo("6");
      assertThat(awaitDecisionPairs(page))
          .as("the would-be visible count of the page at offset %s", offset)
          .containsEntry("visibleCount", String.valueOf(visible));
    }
    assertThat(rowsOfTheGroup)
        .as("the rows of the group's key across all the unfiltered pages")
        .isEqualTo(visible);
  }

  // ---- the routes that answer 428 before they read the row -------------------------------------

  @ParameterizedTest(name = "{0}")
  @EnumSource(EarlyRoute.class)
  @DisplayName(
      "Observe binding: an own key without If-Match is 428 and carries the key in the row and the line, as an allow")
  void anOwnKeyWithoutIfMatchIs428AndCarriesTheKey(EarlyRoute early) {
    Seeded row = seedFor(early, early.ownKey());
    RowState before = stateOfDraft(row.draftId());

    Reply reply =
        sendEarly(early, earlyRequest(early, early.ownKey()), row.specId(), row.draftId());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    assertThat(stateOfDraft(row.draftId())).as("nothing is changed").isEqualTo(before);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision("OBSERVE_ALLOW")
        .reason("IF_MATCH_REQUIRED")
        .grantSource("group")
        .group(early.group)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey())
        .as("the key the plain read evaluated")
        .isEqualTo(early.ownKey());
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_ALLOW")
        .containsEntry("specKey", early.ownKey())
        .containsEntry("status", "428");
    assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
        .as("the key was read without a row lock")
        .isEmpty();
    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the key was read by one plain read")
        .hasSize(1);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Observe binding: an own key in an activation without If-Match is 428 and carries the key in the row and the line, as an allow")
  void anOwnKeyInAnActivationWithoutIfMatchIs428AndCarriesTheKey(ActivationRoute route) {
    Seeded row = seedDraft(route.ownKey(), markerName("observe-activation-own-key"));
    RowState before = stateOfDraft(row.draftId());

    Reply reply = sendActivation(route, activationRequest(route, route.ownKey()), row.draftId());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    assertThat(stateOfDraft(row.draftId())).as("nothing is changed").isEqualTo(before);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision("OBSERVE_ALLOW")
        .reason("IF_MATCH_REQUIRED")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey())
        .as("the key the plain read evaluated")
        .isEqualTo(route.ownKey());
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_ALLOW")
        .containsEntry("specKey", route.ownKey())
        .containsEntry("status", "428");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EarlyRoute.class)
  @DisplayName(
      "Observe binding: a hidden key without If-Match is still 428, with a would-be hide read without a lock")
  void aHiddenKeyWithoutIfMatchIsStill428WithAWouldBeHide(EarlyRoute early) {
    Seeded row = seedFor(early, early.hiddenKey());
    RowState before = stateOfDraft(row.draftId());

    Reply reply =
        sendEarly(early, earlyRequest(early, early.hiddenKey()), row.specId(), row.draftId());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    assertThat(stateOfDraft(row.draftId())).as("nothing is changed").isEqualTo(before);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record).result("FAILURE").decision("OBSERVE_HIDE").reason("NOT_BOUND").group(early.group);
    assertThat(record.getSpecKey()).isEqualTo(early.hiddenKey());
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("operationReason", "IF_MATCH_REQUIRED")
        .containsEntry("status", "428");
    assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
        .as("the key was read without a row lock")
        .isEmpty();
    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the key was read by one plain read")
        .hasSize(1);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EarlyRoute.class)
  @DisplayName(
      "Observe binding: an own key without If-Match is 428 with an allow, an unknown id is 428 with no hide")
  void anOwnKeyAndAnUnknownIdWithoutIfMatchAreStill428WithoutAHide(EarlyRoute early) {
    Seeded row = seedFor(early, early.ownKey());

    Reply own = sendEarly(early, earlyRequest(early, early.ownKey()), row.specId(), row.draftId());
    Reply unknown =
        sendEarly(
            early,
            earlyRequest(early, early.ownKey()),
            "ispec-unknown-" + UUID.randomUUID(),
            "id-draft-unknown-" + UUID.randomUUID());

    assertThat(own.status()).as(own.shortBody()).isEqualTo(428);
    check(awaitOnlyRowFor(own)).decision("OBSERVE_ALLOW").reason("IF_MATCH_REQUIRED");
    assertThat(unknown.status()).as(unknown.shortBody()).isEqualTo(428);
    IdMsAuditRecord unknownRecord = awaitOnlyRowFor(unknown);
    check(unknownRecord).decision("OBSERVE_ALLOW").reason("IF_MATCH_REQUIRED");
    assertThat(unknownRecord.getSpecKey()).as("nothing was evaluated").isNull();
    assertThat(awaitDecisionPairs(unknown)).doesNotContainKey("specKey");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(EarlyRoute.class)
  @DisplayName(
      "Observe binding: a failing plain read of the key is logged and the answer stays 428")
  void aFailingPlainReadIsLoggedAndTheAnswerStays428(EarlyRoute early) {
    Seeded row = seedFor(early, early.hiddenKey());
    Request request = earlyRequest(early, early.hiddenKey());
    GroupRepositoryProbe.failPlainReadBeforeLocks(request.correlationId());

    Reply reply = sendEarly(early, request, row.specId(), row.draftId());

    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the plain read of the key was attempted")
        .isNotEmpty();
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    assertThat(logs.failureLogged("InjectedFailure")).as("the failure is logged").isTrue();
  }

  // ---- an activation without If-Match: the scope lock, then the plain read, then the 428 --------

  private static final String SCOPE_LOCK = "findActivationScopeForUpdate";

  /**
   * The order of an activation without {@code If-Match} under {@code observe}: the activation-scope
   * lock first, then one plain read of the keys of the id, then the {@code 428} with nothing run
   * after the read. The read takes no row lock and no other lock is taken. On PostgreSQL a failed
   * statement aborts the transaction, so a read before the lock whose database error is swallowed
   * would make the lock fail; with the read last, nothing runs after it.
   */
  private void assertTheScopeLockThenOnePlainRead(String correlationId) {
    List<String> calls = GroupRepositoryProbe.calls(correlationId);
    assertThat(calls)
        .as("the activation-scope lock is the first repository call, in %s", calls)
        .first()
        .isEqualTo(SCOPE_LOCK);
    assertThat(calls.subList(1, calls.size()))
        .as("then one plain read of the keys and nothing after it, in %s", calls)
        .hasSize(1)
        .allMatch(name -> name.startsWith("findSpecKeys"))
        .noneMatch(name -> name.endsWith("ForUpdate"));
    assertThat(GroupRepositoryProbe.lockingCalls(correlationId))
        .as("the only lock is the activation scope, taken as before, in %s", calls)
        .containsExactly(SCOPE_LOCK);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Observe binding: a hidden key in an activation without If-Match is still 428, with a would-be hide read after the scope lock")
  void aHiddenKeyInAnActivationWithoutIfMatchIsStill428WithAWouldBeHide(ActivationRoute route) {
    Seeded row = seedDraft(route.hiddenKey(), markerName("observe-activation"));
    RowState before = stateOfDraft(row.draftId());

    Reply reply = sendActivation(route, activationRequest(route, route.hiddenKey()), row.draftId());

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    assertThat(stateOfDraft(row.draftId())).as("nothing is changed").isEqualTo(before);
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision("OBSERVE_HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(GROUP_TWO)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey()).as("the row's key").isEqualTo(route.hiddenKey());
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "OBSERVE_HIDE")
        .containsEntry("reasonCode", "NOT_BOUND")
        .containsEntry("specKey", route.hiddenKey())
        .containsEntry("operationReason", "IF_MATCH_REQUIRED")
        .containsEntry("status", "428");
    assertTheScopeLockThenOnePlainRead(reply.correlationId());
    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the key was read by one plain read")
        .hasSize(1);
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Observe binding: an own key and an unknown id in an activation without If-Match are 428 with no hide")
  void anOwnKeyAndAnUnknownIdInAnActivationWithoutIfMatchAreStill428WithoutAHide(
      ActivationRoute route) {
    Seeded row = seedDraft(route.ownKey(), markerName("observe-activation-own"));
    Seeded unknownRow = unknownRow();

    Reply own = sendActivation(route, activationRequest(route, route.ownKey()), row.draftId());
    Reply unknown =
        sendActivation(route, activationRequest(route, route.ownKey()), unknownRow.draftId());

    assertThat(own.status()).as(own.shortBody()).isEqualTo(428);
    check(awaitOnlyRowFor(own)).decision("OBSERVE_ALLOW").reason("IF_MATCH_REQUIRED");
    assertThat(unknown.status()).as(unknown.shortBody()).isEqualTo(428);
    IdMsAuditRecord unknownRecord = awaitOnlyRowFor(unknown);
    check(unknownRecord).decision("OBSERVE_ALLOW").reason("IF_MATCH_REQUIRED");
    assertThat(unknownRecord.getSpecKey()).as("nothing was evaluated").isNull();
    assertThat(awaitDecisionPairs(unknown)).doesNotContainKey("specKey");
    assertTheScopeLockThenOnePlainRead(own.correlationId());
    assertTheScopeLockThenOnePlainRead(unknown.correlationId());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Observe binding: a failing plain read in an activation without If-Match is logged and the answer stays 428")
  void aFailingPlainReadInAnActivationIsLoggedAndTheAnswerStays428(ActivationRoute route) {
    Seeded row = seedDraft(route.hiddenKey(), markerName("observe-activation-fail"));
    Request request = activationRequest(route, route.hiddenKey());
    GroupRepositoryProbe.failKeyReads(request.correlationId());

    Reply reply = sendActivation(route, request, row.draftId());

    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the plain read of the key was attempted")
        .isNotEmpty();
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    assertThat(logs.failureLogged("InjectedFailure")).as("the failure is logged").isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(ActivationRoute.class)
  @DisplayName(
      "Observe binding: a failing plain read in an activation without If-Match is the last repository call and the answer is the one off gives")
  void aFailingPlainReadInAnActivationIsTheLastCallAndTheAnswerIsTheOffAnswer(
      ActivationRoute route) {
    Seeded row = seedDraft(route.hiddenKey(), markerName("observe-activation-last"));
    RowState before = stateOfDraft(row.draftId());
    Request request = activationRequest(route, route.hiddenKey());
    GroupRepositoryProbe.failKeyReads(request.correlationId());

    Reply reply = sendActivation(route, request, row.draftId());

    List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
    assertThat(calls).as("the request reached the repository").isNotEmpty();
    assertThat(calls.get(calls.size() - 1))
        .as("the failing plain read of the keys is the last repository call, in %s", calls)
        .startsWith("findSpecKeys");
    assertThat(calls)
        .as("the activation-scope lock is taken first and nothing follows the failed read")
        .containsExactly(SCOPE_LOCK, calls.get(calls.size() - 1));
    assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
        .as("no lock but the activation scope")
        .containsExactly(SCOPE_LOCK);
    assertTheExistingIfMatchRequiredAnswer(reply);
    assertThat(stateOfDraft(row.draftId())).as("nothing is changed").isEqualTo(before);
    assertThat(logs.failureLogged("InjectedFailure")).as("the failure is logged").isTrue();
    List<IdMsAuditRecord> records = awaitRowsFor(reply);
    assertThat(records).as("one record for the request").hasSize(1);
    IdMsAuditRecord record = records.get(0);
    check(record).result("FAILURE").reason("IF_MATCH_REQUIRED").group(GROUP_TWO);
    assertThat(record.getDecision())
        .as("the key was never read, so no would-be hide can be recorded")
        .isNotEqualTo("OBSERVE_HIDE");
    assertThat(record.getSpecKey()).as("no key was evaluated").isNull();
  }

  // ---- an id that no row holds is an allow with the operation's reason, never a hide -----------

  @ParameterizedTest(name = "{0}")
  @EnumSource(Retrieve.class)
  @DisplayName(
      "Observe binding: a retrieve of an id that no row holds is 404 with one OBSERVE_ALLOW record and no key")
  void aRetrieveOfAnIdThatNoRowHoldsIsAnObserveAllowWithNoKey(Retrieve retrieve) {
    Seeded unknown = unknownRow();

    Reply reply = get(pathOf(retrieve, unknown), Request.with(busops()).group(GROUP_ONE));

    assertAnIdNoRowHoldsIsAnAllowWithNoKey(reply, GROUP_ONE, "OBSERVE_ALLOW", FIXTURE.sha256());
  }

  @Test
  @DisplayName(
      "Observe binding: a write to an id that no row holds is 404 with one OBSERVE_ALLOW record and no key")
  void aWriteToAnIdThatNoRowHoldsIsAnObserveAllowWithNoKey() {
    Seeded unknown = unknownRow();

    Reply reply =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + unknown.draftId(),
            Request.with(busops())
                .group(GROUP_ONE)
                .ifMatch("\"any-etag\"")
                .body("{\"specKey\": \"" + KEY_OF_GROUP_ONE + "\", \"name\": \"Replaced\"}"));

    assertAnIdNoRowHoldsIsAnAllowWithNoKey(reply, GROUP_ONE, "OBSERVE_ALLOW", FIXTURE.sha256());
  }

  // ---- a write with If-Match to a hidden row proceeds ------------------------------------------

  @Test
  @DisplayName(
      "Observe binding: a write with If-Match to a hidden row is applied as before and audited as the would-be hide")
  void aWriteToAHiddenRowIsAppliedAsBeforeAndAuditedAsAWouldBeHide() {
    Seeded row = seedDraft(KEY_OF_GROUP_TWO, markerName("observe-write"));

    Reply reply =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + row.draftId(),
            Request.with(busops())
                .group(GROUP_ONE)
                .ifMatch(row.draftEtag())
                .body(
                    "{\"specKey\": \"" + KEY_OF_GROUP_TWO + "\", \"name\": \"Replaced Anyway\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(stateOfDraft(row.draftId()).body()).contains("Replaced Anyway");
    check(awaitOnlyRowFor(reply))
        .operation("REPLACE_DRAFT_SPECIFICATION")
        .result("SUCCESS")
        .decision("OBSERVE_HIDE")
        .reason("NOT_BOUND");
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("operationReason", "DRAFT_SPECIFICATION_REPLACED")
        .containsEntry("status", "200");
  }

  // ---- a failure in the evaluation or the extra count ------------------------------------------

  private enum Evaluated {
    CREATE,
    RETRIEVE,
    LIST
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Evaluated.class)
  @DisplayName(
      "Observe binding: a failure in the binding evaluation gives today's response and is logged")
  void aFailureInTheEvaluationGivesTodaysResponseAndIsLogged(Evaluated evaluated) {
    String name = markerName("observe-inject");
    Seeded row = seedActive(KEY_OF_GROUP_ONE, name);
    GroupFailureInjection.arm(Stage.BINDING);

    Reply reply =
        switch (evaluated) {
          case CREATE -> createAs(GROUP_ONE, GroupAuthorizationFixtures.createBody(UNBOUND_KEY));
          case RETRIEVE ->
              get(SPEC_BASE + "/" + row.specId(), Request.with(busops()).group(GROUP_ONE));
          case LIST ->
              get(
                  SPEC_BASE + "?offset=0&limit=5&name=" + name,
                  Request.with(busops()).group(GROUP_ONE));
        };

    assertThat(GroupFailureInjection.reached(Stage.BINDING))
        .as("the binding bean was on the request path of %s", evaluated)
        .isPositive();
    assertThat(reply.status()).as(reply.shortBody()).isIn(200, 201);
    assertThat(logs.failureLogged("InjectedFailure")).as("the failure is logged").isTrue();
  }

  @Test
  @DisplayName(
      "Observe binding: a failure in the extra list count gives today's response and is logged")
  void aFailureInTheExtraCountGivesTodaysResponseAndIsLogged() {
    String name = markerName("observe-count");
    seedRowsOf(name);
    Request request = Request.with(busops()).group(GROUP_ONE);
    GroupRepositoryProbe.failCounts(request.correlationId());

    Reply reply = get(SPEC_BASE + "?offset=0&limit=20&name=" + name, request);

    assertThat(GroupRepositoryProbe.calls(reply.correlationId()))
        .as("the extra count of the list went through the repository")
        .anyMatch(call -> call.startsWith("count"));
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).as("today's unfiltered list").hasSize(6);
    assertThat(logs.failureLogged("InjectedFailure")).as("the failure is logged").isTrue();
  }

  // ---- the status ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "Observe binding: the status reports the filter registered, the rules loaded and observe")
  void theStatusReportsTheFilterRegistered() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }

  // ---- the log-only count (OpenSpec change id-ms-group-list-cost, task 2.5) ---------------------

  @ParameterizedTest(name = "limit {0}")
  @ValueSource(ints = {20, 6, 3})
  @DisplayName(
      "Observe binding: the log-only count is one count call on every list, and the response is read from the plain list")
  void theLogOnlyCountIsOneCountCallAndNoKeyedPageIsRead(int limit) {
    String name = markerName("observe-count-once");
    seedRowsOf(name);
    Request request = Request.with(busops()).group(GROUP_ONE);

    Reply reply = get(SPEC_BASE + "?offset=0&limit=" + limit + "&name=" + name, request);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).as("the response is the unfiltered list").hasSize(Math.min(limit, 6));
    assertThat(reply.header("X-Total-Count")).isEqualTo("6");
    List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
    assertThat(calls.stream().filter(call -> call.startsWith("count")).toList())
        .as("the visible count of the log line is one count, whatever the window: %s", calls)
        .hasSize(1);
    assertThat(calls)
        .as("observe reads the plain list, never the page of the visible keys")
        .doesNotContain("findVisible");
    assertThat(awaitDecisionPairs(reply)).containsEntry("visibleCount", "3");
  }
}
