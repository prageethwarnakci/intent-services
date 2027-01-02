package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

/**
 * An existing specification outside the group's keys is hidden, under {@code enforce} (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, task 2.9; capability {@code
 * id-ms-group-binding}, requirement "An existing specification outside the group's keys is hidden";
 * ID-AC-029; ADR-021 11.1 step 9, 11.3, 13.2). The application runs with the {@code mode-enforce}
 * rules: {@code g1} ({@code busops}) is bound to {@code hospital-slice}, {@code g2} ({@code
 * devops}) to {@code campus-wifi}.
 *
 * <p>For every identified-resource route, a request for a row of a key the group does not own is
 * compared, field by field, with the same request for an id that does not exist: status, body (the
 * requested id masked), content type, language, platform-extension header, cache control and the
 * correlation header, and neither carries {@code ETag}, {@code Location}, {@code Content-Location}
 * or {@code Last-Modified}. The comparison is made with no {@code If-Match}, a stale one and the
 * current one, because the hidden answer comes before {@code 428} and {@code 412}. A hidden write
 * takes no row lock and changes nothing. Response time is an assessed residual of the evidence, not
 * a claim of this test (specification 3.15; ADR-021 13.2).
 */
class GroupBindingHiddenRowsEnforceFunctionalTest extends GroupBindingEnforceFunctionalTestBase {

  private enum IfMatch {
    NONE,
    STALE,
    CURRENT
  }

  private enum Row {
    ACTIVE,
    DRAFT
  }

  /**
   * One identified-resource route, requested by {@code group}. The group's own key is the one it is
   * bound to and the hidden key is the other group's.
   */
  private enum Route {
    RETRIEVE_BY_ID(GROUP_ONE, Row.ACTIVE, HttpMethod.GET, "/{specId}", null, 200, false),
    RETRIEVE_BY_ID_AND_VERSION(
        GROUP_ONE, Row.ACTIVE, HttpMethod.GET, "/{specId}?version={version}", null, 200, false),
    RETRIEVE_BY_DRAFT_ID(
        GROUP_ONE, Row.DRAFT, HttpMethod.GET, "/draft/{draftId}", null, 200, false),
    REPLACE_DRAFT(
        GROUP_ONE,
        Row.DRAFT,
        HttpMethod.PUT,
        "/draft/{draftId}",
        key -> "{\"specKey\": \"" + key + "\", \"name\": \"Replaced\"}",
        200,
        true),
    PATCH_DRAFT(
        GROUP_ONE,
        Row.DRAFT,
        HttpMethod.PATCH,
        "/draft/{draftId}",
        key -> "{\"name\": \"Patched\"}",
        200,
        true),
    ACTIVATE_BY_PUT(
        GROUP_TWO,
        Row.DRAFT,
        HttpMethod.PUT,
        "/draft/{draftId}",
        key -> activationBody(key),
        200,
        true),
    ACTIVATE_BY_PATCH(
        GROUP_TWO,
        Row.DRAFT,
        HttpMethod.PATCH,
        "/draft/{draftId}",
        key -> "{\"lifecycleStatus\": \"ACTIVE\"}",
        200,
        true),
    RETIRE(GROUP_TWO, Row.ACTIVE, HttpMethod.DELETE, "/{specId}", null, 204, true),
    DELETE_DRAFT(GROUP_TWO, Row.DRAFT, HttpMethod.DELETE, "/draft/{draftId}", null, 204, true);

    final String group;
    final Row row;
    final HttpMethod method;
    final String template;
    final UnaryOperator<String> body;
    final int successStatus;
    final boolean takesIfMatch;

    Route(
        String group,
        Row row,
        HttpMethod method,
        String template,
        UnaryOperator<String> body,
        int successStatus,
        boolean takesIfMatch) {
      this.group = group;
      this.row = row;
      this.method = method;
      this.template = template;
      this.body = body;
      this.successStatus = successStatus;
      this.takesIfMatch = takesIfMatch;
    }

    String ownKey() {
      return GROUP_ONE.equals(group) ? KEY_OF_GROUP_ONE : KEY_OF_GROUP_TWO;
    }

    String hiddenKey() {
      return GROUP_ONE.equals(group) ? KEY_OF_GROUP_TWO : KEY_OF_GROUP_ONE;
    }

    boolean isWrite() {
      return takesIfMatch;
    }
  }

  private Seeded seed(Route route, String key) {
    String name = markerName("hidden");
    return route.row == Row.ACTIVE ? seedActive(key, name) : seedDraft(key, name);
  }

  private static String etagOf(Route route, Seeded row) {
    return route.row == Row.ACTIVE ? row.activeEtag() : row.draftEtag();
  }

  private static String ifMatchValue(IfMatch mode, String currentEtag) {
    return switch (mode) {
      case NONE -> null;
      case STALE -> "\"stale-etag\"";
      case CURRENT -> currentEtag;
    };
  }

  private Reply request(
      Route route, String bodyKey, String specId, String draftId, String version, String ifMatch) {
    String path =
        SPEC_BASE
            + route
                .template
                .replace("{specId}", specId)
                .replace("{draftId}", draftId)
                .replace("{version}", version == null ? "1.1" : version);
    String token = GROUP_ONE.equals(route.group) ? busops() : devops();
    Request request = Request.with(token).group(route.group);
    if (ifMatch != null) {
      request.ifMatch(ifMatch);
    }
    if (route.body != null) {
      request.body(route.body.apply(bodyKey));
    }
    return send(route.method, path, request);
  }

  static Stream<Arguments> hiddenCases() {
    List<Arguments> cases = new ArrayList<>();
    for (Route route : Route.values()) {
      if (route.takesIfMatch) {
        for (IfMatch mode : IfMatch.values()) {
          cases.add(Arguments.of(route, mode));
        }
      } else {
        cases.add(Arguments.of(route, IfMatch.NONE));
      }
    }
    return cases.stream();
  }

  // ---- hidden equals unknown, field by field ---------------------------------------------------

  @ParameterizedTest(name = "{0} with If-Match {1}")
  @MethodSource("hiddenCases")
  @DisplayName(
      "Hidden rows: a row of another group's key is answered as an unknown id, field by field")
  void aHiddenRowIsAnsweredAsAnUnknownOne(Route route, IfMatch mode) {
    Seeded row = seed(route, route.hiddenKey());
    String unknownSpecId = "ispec-unknown-" + UUID.randomUUID().toString().substring(0, 8);
    String unknownDraftId = "id-draft-unknown-" + UUID.randomUUID().toString().substring(0, 8);
    String ifMatch = ifMatchValue(mode, etagOf(route, row));
    RowState before = stateOfDraft(row.draftId());
    long records = recordRepository.count();
    long outboxRows = outboxRepository.count();

    Reply hidden =
        request(route, route.hiddenKey(), row.specId(), row.draftId(), row.version(), ifMatch);
    Reply unknown =
        request(route, route.hiddenKey(), unknownSpecId, unknownDraftId, row.version(), ifMatch);

    Snapshot unknownAnswer = snapshot(unknown, unknownSpecId, unknownDraftId);
    Snapshot hiddenAnswer = snapshot(hidden, row.specId(), row.draftId());
    assertThat(unknownAnswer.status()).as("the unknown id: %s", unknown.shortBody()).isEqualTo(404);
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
    assertThat(stateOfDraft(row.draftId())).as("nothing is changed").isEqualTo(before);
    assertThat(recordRepository.count()).as("no specification row appears").isEqualTo(records);
    assertThat(outboxRepository.count()).as("no event").isEqualTo(outboxRows);

    IdMsAuditRecord record = awaitOnlyRowFor(hidden);
    check(record)
        .result("FAILURE")
        .decision("HIDE")
        .reason("NOT_BOUND")
        .grantSource("group")
        .group(route.group)
        .policyVersion(FIXTURE.sha256());
    assertThat(record.getSpecKey())
        .as("the key the binding was evaluated on")
        .isEqualTo(route.hiddenKey());
  }

  // ---- an unknown row without If-Match is 404 under enforce -----------------------------------

  static Stream<Route> writeRoutes() {
    return Stream.of(Route.values()).filter(Route::isWrite);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeRoutes")
  @DisplayName("Hidden rows: an unknown row without If-Match is 404 under enforce, not 428")
  void anUnknownRowWithoutIfMatchIsNotFoundUnderEnforce(Route route) {
    Reply reply =
        request(
            route,
            route.hiddenKey(),
            "ispec-unknown-" + UUID.randomUUID(),
            "id-draft-unknown-" + UUID.randomUUID(),
            null,
            null);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INTENT_SPECIFICATION_NOT_FOUND");
  }

  // ---- an id that no row holds is an allow with the operation's reason, never a hide -----------

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = Route.class,
      names = {
        "RETRIEVE_BY_ID",
        "RETRIEVE_BY_ID_AND_VERSION",
        "RETRIEVE_BY_DRAFT_ID",
        "REPLACE_DRAFT"
      })
  @DisplayName(
      "Hidden rows: an id that no row holds is 404 with one ALLOW record, no key and the operation's reason")
  void anIdThatNoRowHoldsIsAuditedAsAnAllowWithNoKey(Route route) {
    Seeded unknown = unknownRow();
    String ifMatch = route.takesIfMatch ? "\"any-etag\"" : null;

    Reply reply =
        request(
            route, route.ownKey(), unknown.specId(), unknown.draftId(), unknown.version(), ifMatch);

    assertAnIdNoRowHoldsIsAnAllowWithNoKey(reply, route.group, "ALLOW", FIXTURE.sha256());
  }

  // ---- the negative half: a row of the group's own key keeps today's order --------------------

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeRoutes")
  @DisplayName("Hidden rows: a row of the group's own key without If-Match is still 428")
  void aBoundRowWithoutIfMatchIsStill428(Route route) {
    Seeded row = seed(route, route.ownKey());

    Reply reply = request(route, route.ownKey(), row.specId(), row.draftId(), row.version(), null);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeRoutes")
  @DisplayName("Hidden rows: a row of the group's own key with a stale If-Match is still 412")
  void aBoundRowWithAStaleIfMatchIsStill412(Route route) {
    Seeded row = seed(route, route.ownKey());

    Reply reply =
        request(
            route, route.ownKey(), row.specId(), row.draftId(), row.version(), "\"stale-etag\"");

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(412);
    assertThat(json(reply).path("reason").asText()).isEqualTo("ETAG_MISMATCH");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Route.class)
  @DisplayName("Hidden rows: a row of the group's own key is served and written as before")
  void aBoundRowIsServedAsBefore(Route route) {
    Seeded row = seed(route, route.ownKey());

    String ifMatch = route.takesIfMatch ? etagOf(route, row) : null;

    Reply reply =
        request(route, route.ownKey(), row.specId(), row.draftId(), row.version(), ifMatch);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(route.successStatus);
    // An activation also retires the earlier active version of the lineage, which is a second row
    // of the same request: the record of an effect, with no group decision fields (ID-AC-062).
    // Every other row of the request carries the one decision.
    for (IdMsAuditRecord record : awaitRowsFor(reply)) {
      if ("RETIRE_PREVIOUS_ACTIVE_SPECIFICATION".equals(record.getOperation())) {
        check(record).decision(null).group(null).grantSource(null);
      } else {
        check(record).decision("ALLOW").group(route.group).grantSource("group");
      }
    }
  }

  // ---- a hidden write takes no row lock; a bound one reads the key before its locks -----------

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeRoutes")
  @DisplayName("Hidden rows: a hidden write takes no row lock, only a plain read of the key")
  void aHiddenWriteTakesNoRowLock(Route route) {
    Seeded row = seed(route, route.hiddenKey());

    Reply reply =
        request(
            route,
            route.hiddenKey(),
            row.specId(),
            row.draftId(),
            row.version(),
            etagOf(route, row));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
    assertThat(GroupRepositoryProbe.lockingCalls(reply.correlationId()))
        .as("no locking read, in %s", calls)
        .isEmpty();
    assertThat(GroupRepositoryProbe.plainCalls(reply.correlationId()))
        .as("the key was read by a plain read, in %s", calls)
        .isNotEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("writeRoutes")
  @DisplayName("Hidden rows: a bound write reads the key before it takes any lock")
  void aBoundWriteReadsTheKeyBeforeItTakesItsLocks(Route route) {
    Seeded row = seed(route, route.ownKey());

    Reply reply =
        request(
            route, route.ownKey(), row.specId(), row.draftId(), row.version(), etagOf(route, row));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(route.successStatus);
    List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
    assertThat(calls).as("the repository calls of the write").isNotEmpty();
    assertThat(calls.get(0))
        .as("the first call is a plain read of the key, not a lock, in %s", calls)
        .doesNotEndWith("ForUpdate");
    assertThat(calls.stream().anyMatch(name -> name.endsWith("ForUpdate")))
        .as("the write still takes its locks afterwards, in %s", calls)
        .isTrue();
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = Route.class,
      names = {"ACTIVATE_BY_PUT", "ACTIVATE_BY_PATCH"})
  @DisplayName(
      "Hidden rows: for an activation the plain read of the key precedes the activation-scope lock")
  void anActivationReadsTheKeyBeforeTheActivationScopeLock(Route route) {
    Seeded row = seed(route, route.ownKey());

    Reply reply =
        request(
            route, route.ownKey(), row.specId(), row.draftId(), row.version(), etagOf(route, row));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    List<String> calls = GroupRepositoryProbe.calls(reply.correlationId());
    int scopeLock = calls.indexOf("findActivationScopeForUpdate");
    assertThat(scopeLock).as("the activation-scope lock was taken, in %s", calls).isNotNegative();
    assertThat(calls.subList(0, scopeLock))
        .as("a plain read of the key comes before the activation-scope lock, in %s", calls)
        .isNotEmpty()
        .noneMatch(name -> name.endsWith("ForUpdate"));
  }
}
