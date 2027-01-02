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
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupRepositoryProbe;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The create binding under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.8 and the service-layer denial of task 3.2;
 * capability {@code id-ms-group-binding}, requirement "A create is refused for an unbound key";
 * ID-AC-014, ID-AC-028; ADR-021 11.3, 13.2; specification 3.15 "Specification keys"). The
 * application runs with the {@code mode-enforce} rules: {@code g1} ({@code busops}) is bound to
 * {@code hospital-slice}, {@code g2} ({@code devops}) to {@code campus-wifi}, and {@code
 * unlisted-slice} is in no group's list.
 *
 * <p>A create is checked on the key as it will be stored (trimmed), before payload validation and
 * before the lineage is resolved, for the first draft of a key and for every later draft alike. A
 * refusal creates no record and no event, makes no repository call, and writes the one failure
 * record. A group with no list and one with an empty list are in {@link
 * GroupBindingNoListEnforceFunctionalTest}; a {@code *} entry is in {@code
 * GroupWildcardPolicyEnforceFunctionalTest}.
 */
class GroupBindingCreateEnforceFunctionalTest extends GroupBindingEnforceFunctionalTestBase {

  private static String tokenOf(String group) {
    return GROUP_ONE.equals(group) ? busops() : devops();
  }

  private static String roleOf(String group) {
    return GROUP_ONE.equals(group) ? "busops" : "devops";
  }

  private Reply create(String group, String body) {
    return post(SPEC_BASE, Request.with(tokenOf(group)).group(group).body(body));
  }

  private static String body(String key) {
    return GroupAuthorizationFixtures.createBody(key);
  }

  // ---- bound and unbound ---------------------------------------------------------------------

  static Stream<Arguments> boundCreates() {
    return Stream.of(
        Arguments.of(GROUP_ONE, KEY_OF_GROUP_ONE), Arguments.of(GROUP_TWO, KEY_OF_GROUP_TWO));
  }

  @ParameterizedTest(name = "{0} creates its bound key {1}")
  @MethodSource("boundCreates")
  @DisplayName("Create binding: a group creates a draft of its bound key, as before")
  void aBoundKeyIsCreatedAsBefore(String group, String key) {
    long records = recordRepository.count();

    Reply reply = create(group, body(key));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(reply.header("ETag")).isNotNull();
    assertThat(reply.header("Location")).isNotNull();
    assertThat(recordRepository.count()).isEqualTo(records + 1);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .operation("CREATE_SPECIFICATION")
        .result("SUCCESS")
        .reason("SPECIFICATION_CREATED")
        .decision("ALLOW")
        .grantSource("group")
        .group(group)
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertThat(row.getSpecKey()).isEqualTo(key);
  }

  static Stream<Arguments> unboundCreates() {
    return Stream.of(
        Arguments.of(GROUP_ONE, UNBOUND_KEY), // a key in no list
        Arguments.of(GROUP_TWO, UNBOUND_KEY),
        Arguments.of(GROUP_ONE, KEY_OF_GROUP_TWO), // a key in another group's list
        Arguments.of(GROUP_TWO, KEY_OF_GROUP_ONE));
  }

  @ParameterizedTest(name = "{0} cannot create {1}")
  @MethodSource("unboundCreates")
  @DisplayName("Create binding: an unbound key is 403 GROUP_NOT_AUTHORIZED, with nothing stored")
  void anUnboundKeyIsRefusedBeforeAnythingIsLookedUpOrStored(String group, String key) {
    long records = recordRepository.count();
    long outboxRows = outboxRepository.count();

    Reply reply = create(group, body(key));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(reply.header("ETag")).as("a refusal has no validator").isNull();
    assertThat(reply.header("Location")).as("a refusal has no location").isNull();
    assertThat(recordRepository.count()).as("no specification row").isEqualTo(records);
    assertThat(outboxRepository.count()).as("no outbox row, so no event").isEqualTo(outboxRows);
    assertThat(GroupRepositoryProbe.calls(reply.correlationId()))
        .as("no lineage lookup, and no other repository call, before the refusal")
        .isEmpty();
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .operation("CREATE_SPECIFICATION")
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .grantSource("group")
        .group(group)
        .tokenRoles(roleOf(group))
        .derivedRoles(roleOf(group))
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertThat(row.getSpecKey()).as("the key the binding was evaluated on").isEqualTo(key);
  }

  @Test
  @DisplayName(
      "Create binding: a service-layer denial is mapped to GROUP_NOT_AUTHORIZED, not a role")
  void aServiceLayerDenialIsNotAnInsufficientRoleAnswer() {
    Reply reply = create(GROUP_ONE, body(UNBOUND_KEY));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(reply.body()).doesNotContain("INSUFFICIENT_ROLE");
    // The failure record is the global handler's, with the group's reason, not the role reason.
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    assertThat(row.getReasonCode()).isEqualTo("GROUP_NOT_AUTHORIZED");
    assertThat(row.getResult()).isEqualTo("FAILURE");
  }

  @Test
  @DisplayName("Create binding: a later draft of an existing lineage is checked like the first")
  void aLaterDraftOfAnExistingLineageIsCheckedLikeTheFirst() {
    Seeded bound = seedActive(KEY_OF_GROUP_TWO, markerName("later-bound"));
    seedActive(UNBOUND_KEY, markerName("later-unbound"));
    long records = recordRepository.count();

    Reply allowed = create(GROUP_TWO, body(KEY_OF_GROUP_TWO));
    Reply refused = create(GROUP_ONE, body(UNBOUND_KEY));

    assertThat(allowed.status()).as(allowed.shortBody()).isEqualTo(201);
    assertThat(json(allowed).path("id").asText())
        .as("a later draft of the same lineage")
        .isEqualTo(bound.specId());
    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(recordRepository.count())
        .as("only the allowed draft was stored")
        .isEqualTo(records + 1);
  }

  // ---- the key as stored -----------------------------------------------------------------------

  @Test
  @DisplayName("Create binding: a key with surrounding spaces is checked as stored (trimmed)")
  void aKeyWithSurroundingSpacesIsCheckedAsStored() {
    Reply bound = create(GROUP_ONE, "{\"specKey\": \"  hospital-slice \", \"name\": \"Spaces\"}");
    Reply unbound = create(GROUP_ONE, "{\"specKey\": \" unlisted-slice  \", \"name\": \"Spaces\"}");

    assertThat(bound.status()).as(bound.shortBody()).isEqualTo(201);
    assertThat(recordRepository.findByDraftId(draftIdOf(bound)).orElseThrow().getSpecKey())
        .as("stored trimmed, and checked as stored")
        .isEqualTo(KEY_OF_GROUP_ONE);
    assertSecurityErrorResponse(unbound, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(awaitOnlyRowFor(unbound).getSpecKey())
        .as("the evaluated key is the stored one")
        .isEqualTo(UNBOUND_KEY);
  }

  // ---- no usable key keeps its 422, and the key check runs before validation -----------------

  static Stream<Arguments> bodiesWithNoUsableKey() {
    return Stream.of(
        Arguments.of("no specKey", "{\"name\": \"x\"}"),
        Arguments.of("a null specKey", "{\"specKey\": null, \"name\": \"x\"}"),
        Arguments.of("a blank specKey", "{\"specKey\": \"   \", \"name\": \"x\"}"),
        Arguments.of("an empty specKey", "{\"specKey\": \"\", \"name\": \"x\"}"),
        Arguments.of("a specKey that is not text", "{\"specKey\": 42, \"name\": \"x\"}"));
  }

  @ParameterizedTest(name = "{0} keeps 422 VALIDATION_FAILED")
  @MethodSource("bodiesWithNoUsableKey")
  @DisplayName("Create binding: a body with no usable specKey keeps the existing 422")
  void aBodyWithNoUsableKeyKeepsItsValidationFailure(String label, String body) {
    long records = recordRepository.count();

    Reply reply = create(GROUP_ONE, body);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(422);
    assertThat(json(reply).path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(recordRepository.count()).isEqualTo(records);
  }

  static Stream<Arguments> bodiesInvalidBeyondTheKey() {
    return Stream.of(
        Arguments.of("a blank name", "\"name\": \"\"", 422),
        Arguments.of("a server-managed field", "\"name\": \"x\", \"id\": \"forbidden\"", 400));
  }

  @ParameterizedTest(name = "{0}: 403 for an unbound key, the existing answer for a bound one")
  @MethodSource("bodiesInvalidBeyondTheKey")
  @DisplayName("Create binding: the key check runs before payload validation")
  void theKeyCheckRunsBeforePayloadValidation(String label, String rest, int boundStatus) {
    Reply unbound = create(GROUP_ONE, "{\"specKey\": \"" + UNBOUND_KEY + "\", " + rest + "}");
    Reply bound = create(GROUP_ONE, "{\"specKey\": \"" + KEY_OF_GROUP_ONE + "\", " + rest + "}");

    assertSecurityErrorResponse(unbound, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    // The negative half: the same invalid body for a bound key is the existing validation answer.
    assertThat(bound.status()).as(bound.shortBody()).isEqualTo(boundStatus);
  }

  // ---- a group that is not bound at all --------------------------------------------------------

  @Test
  @DisplayName("Create binding: a group with no entry under coarse-only meets no binding")
  void aGroupWithNoEntryUnderCoarseOnlyCreatesAnyKey() {
    Reply reply =
        post(SPEC_BASE, Request.with(devops()).group(UNCONFIGURED_GROUP).body(body(UNBOUND_KEY)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    check(awaitOnlyRowFor(reply)).decision("ALLOW").grantSource("coarse-only");
  }

  // ---- the status ------------------------------------------------------------------------------

  @Autowired private GroupAuthorizationStatus status;

  @Test
  @DisplayName(
      "Create binding: the status reports the filter registered, the rules loaded and enforce")
  void theStatusReportsTheFilterRegistered() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.ENFORCE);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }

  // ---- the structured decision line ------------------------------------------------------------

  @Test
  @DisplayName("Create binding: the decision line of a create names the evaluated key")
  void theDecisionLineNamesTheEvaluatedKey() {
    Reply allowed = create(GROUP_ONE, body(KEY_OF_GROUP_ONE));
    Reply refused = create(GROUP_ONE, body(UNBOUND_KEY));

    assertThat(awaitDecisionPairs(allowed))
        .containsEntry("decision", "ALLOW")
        .containsEntry("specKey", KEY_OF_GROUP_ONE);
    assertThat(awaitDecisionPairs(refused))
        .containsEntry("decision", "DENY")
        .containsEntry("reasonCode", "GROUP_NOT_AUTHORIZED")
        .containsEntry("groupId", GROUP_ONE)
        .containsEntry("specKey", UNBOUND_KEY);
  }

  @Test
  @DisplayName(
      "Create binding: a caller-chosen key cannot split the decision line or forge a field")
  void aCallerChosenKeyCannotForgeFieldsOfTheDecisionLine() {
    String hostile = "evil key=1 groupId=g9 decision=ALLOW";

    Reply refused = create(GROUP_ONE, body(hostile));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    awaitDecisionPairs(refused);
    List<String> lines =
        logs.decisionLines(refused.correlationId()).stream()
            .filter(line -> line.startsWith("group decision"))
            .toList();
    assertThat(lines).hasSize(1);
    String line = lines.get(0);
    assertThat(line.split("groupId=", -1)).as("one groupId pair in: %s", line).hasSize(2);
    assertThat(line)
        .contains("groupId=g1")
        .contains("decision=DENY")
        .doesNotContain("decision=ALLOW");
    assertThat(line.split(" decision=", -1)).as("one decision pair in: %s", line).hasSize(2);
  }

  /** The key as JSON text: the escape is decoded by the service, so it reaches the check raw. */
  static Stream<Arguments> keysWithAControlCharacter() {
    return Stream.of(
        Arguments.of("a tab", "evil\\tkey"),
        Arguments.of("a line feed", "evil\\nkey decision=ALLOW"),
        Arguments.of("an escape", "evil\\u001bkey"),
        Arguments.of("a carriage return", "evil\\rkey"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("keysWithAControlCharacter")
  @DisplayName(
      "Create binding: a caller-chosen key with a control character is cleaned like the route")
  void aCallerChosenKeyIsCleanedOfControlCharacters(String label, String escapedKey) {
    Reply refused = create(GROUP_ONE, body(escapedKey));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    Map<String, String> pairs = awaitDecisionPairs(refused);
    assertThat(pairs)
        .containsEntry("decision", "DENY")
        .containsEntry("groupId", GROUP_ONE)
        .containsKey("specKey");
    assertThat(pairs.get("specKey"))
        .as("the evaluated key as logged: no space, no =, no control character")
        .isNotEmpty()
        .doesNotContain(" ")
        .doesNotContain("=")
        .matches("[^\\p{Cntrl}]*");
    List<String> lines =
        logs.decisionLines(refused.correlationId()).stream()
            .filter(line -> line.startsWith("group decision"))
            .toList();
    assertThat(lines).hasSize(1);
    assertThat(lines.get(0))
        .as("one line, with no control character in it")
        .matches("[^\\p{Cntrl}]*");
  }
}
