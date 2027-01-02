package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_THREE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * Role resolution under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.4; capability {@code
 * id-ms-group-context-filter}, requirement "Roles come from the group's entry and a disagreeing
 * token is refused"; ID-AC-014, ID-AC-028, ID-AC-031; ADR-021 11.1 steps 3 and 5, 11.6, 13.4). The
 * application runs with the {@code roles-enforce} rules: {@code g1} holds {@code busops}, {@code
 * g2} {@code devops}, both bound to the same key, {@code g3} holds {@code hubops}; the unconfigured
 * default is {@code coarse-only}.
 *
 * <p>Under {@code enforce} the entry's roles replace the token's authorities, so a configured
 * caller with no roles of its own proceeds on the entry's roles, and a token that claims a role
 * outside the entry is refused. The route rules and the {@code lifecycleStatus} field rule run
 * unchanged on the resolved roles. The audit {@code caller_identity} stays the token {@code sub}.
 * Cases that compare a refusal with its positive half pass on today's code for the half that does
 * not need the filter; the half that does is what fails first.
 */
class GroupRoleResolutionEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "role-resolution-caller";

  @Autowired private GroupAuthorizationStatus status;

  private static String token(String subject, String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), subject);
  }

  private static String noRoles(String subject) {
    return GroupTestTokens.withEmptyRoles(subject);
  }

  /** A draft of {@code key} created by g2, returned with the ETag the create answered. */
  private record Draft(String draftId, String etag, String key) {}

  private Draft draftOf(String key) {
    Reply created = createDraftAs(token(CALLER, "devops"), GROUP_TWO, key);
    return new Draft(draftIdOf(created), created.header("ETag"), key);
  }

  // ---- the ID-AC-028 sequence
  // --------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-028: a g1 caller whose token carries devops is a role mismatch, on any request")
  void aG1CallerWhoseTokenCarriesDevopsIsAMismatch() {
    String claimsDevops = token(CALLER, "devops");

    Reply onList = list(Request.with(claimsDevops).group(GROUP_ONE));
    Reply onHub =
        get(SPEC_BASE + "/hub/some-subscription", Request.with(claimsDevops).group(GROUP_ONE));
    Reply onCreate = createDraftAs(claimsDevops, GROUP_ONE, SHARED_KEY);

    for (Reply reply : List.of(onList, onHub, onCreate)) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
      check(onlyRowFor(reply))
          .result("FAILURE")
          .decision("DENY")
          .reason("GROUP_ROLE_MISMATCH")
          .group("g1")
          .tokenRoles("devops")
          .derivedRoles("busops")
          .policyVersion(FIXTURE.sha256())
          .caller(CALLER);
    }
  }

  @Test
  @DisplayName("ID-AC-028: a g1 caller whose token carries busops or no roles cannot activate")
  void aG1CallerCannotActivate() {
    Draft draft = draftOf(SHARED_KEY);

    Reply withBusops =
        activateDraftAs(
            token(CALLER, "busops"), GROUP_ONE, draft.draftId(), draft.etag(), SHARED_KEY);
    Reply withNoRoles =
        activateDraftAs(noRoles(CALLER), GROUP_ONE, draft.draftId(), draft.etag(), SHARED_KEY);

    for (Reply reply : List.of(withBusops, withNoRoles)) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    }
    // The draft is still a draft: nothing was activated.
    assertThat(recordRepository.findByDraftId(draft.draftId()).orElseThrow().getLifecycleStatus())
        .hasToString("DRAFT");
  }

  @Test
  @DisplayName(
      "ID-AC-028: a g2 caller whose token carries no roles activates, on the entry's roles")
  void aG2CallerWithNoTokenRolesActivates() {
    // The key g2 is bound to. The database is shared by every functional test class, and a second
    // activation of a key also retires the earlier active version, which writes a second row; so
    // the earlier active version is retired first and this activation is the first of its lineage.
    String key = SHARED_KEY;
    retireActiveVersionOf(key, token(CALLER, "devops"), GROUP_TWO);
    Draft draft = draftOf(key);

    Reply activated =
        activateDraftAs(noRoles(CALLER), GROUP_TWO, draft.draftId(), draft.etag(), key);

    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    assertThat(json(activated).path("lifecycleStatus").asText()).isEqualTo("ACTIVE");
    // One row for the request, and it is the success record of the activation, now with the group
    // columns: the derived roles are the entry's, the token roles are the empty string.
    IdMsAuditRecord row = onlyRowFor(activated);
    check(row)
        .result("SUCCESS")
        .decision("ALLOW")
        .grantSource("group")
        .group("g2")
        .derivedRoles("devops")
        .tokenRoles()
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertThat(row.getTokenRoles())
        .as("an empty roles claim is the empty string, not null")
        .isEmpty();
  }

  @Test
  @DisplayName("ID-AC-028: a g1 caller creates a draft of its key, as before")
  void aG1CallerCreatesADraftOfItsKey() {
    Reply created = createDraftAs(token(CALLER, "busops"), GROUP_ONE, SHARED_KEY);

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    check(onlyRowFor(created)).result("SUCCESS").decision("ALLOW").group("g1").caller(CALLER);
  }

  // ---- matching roles, no roles, and an over-claiming token
  // --------------------------------------

  @Test
  @DisplayName("Roles: a token whose roles equal the entry's passes, on the entry's roles")
  void matchingRolesPass() {
    Reply reply = list(Request.with(token(CALLER, "devops")).group(GROUP_TWO));

    assertThat(reply.status()).isEqualTo(200);
    check(onlyRowFor(reply))
        .decision("ALLOW")
        .grantSource("group")
        .group("g2")
        .derivedRoles("devops")
        .tokenRoles("devops")
        .caller(CALLER);
  }

  @Test
  @DisplayName("Roles: a configured caller whose token has no roles proceeds on the entry's roles")
  void aConfiguredCallerWithNoRolesProceedsOnTheEntry() {
    Reply emptyClaim = list(Request.with(noRoles(CALLER)).group(GROUP_ONE));
    Reply absentClaim =
        list(Request.with(GroupTestTokens.withoutRolesClaim(CALLER)).group(GROUP_ONE));

    assertThat(emptyClaim.status()).as(emptyClaim.shortBody()).isEqualTo(200);
    assertThat(absentClaim.status()).as(absentClaim.shortBody()).isEqualTo(200);
    check(onlyRowFor(emptyClaim))
        .decision("ALLOW")
        .derivedRoles("busops")
        .group("g1")
        .caller(CALLER);
    assertThat(onlyRowFor(emptyClaim).getTokenRoles()).isEmpty();
  }

  @Test
  @DisplayName(
      "Roles: the entry's roles bound the caller: a g1 caller with no roles cannot use a hub")
  void theEntrysRolesBoundTheCaller() {
    Reply reply =
        get(SPEC_BASE + "/hub/some-subscription", Request.with(noRoles(CALLER)).group(GROUP_ONE));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
  }

  // ---- an unconfigured group under coarse-only
  // -----------------------------------------------------

  @Test
  @DisplayName("Roles: a group with no entry under coarse-only uses the token's roles")
  void anUnconfiguredGroupUsesTheTokensRoles() {
    Reply allowed = list(Request.with(token(CALLER, "busops")).group(UNCONFIGURED_GROUP));
    Reply noRolesReply = list(Request.with(noRoles(CALLER)).group(UNCONFIGURED_GROUP));

    assertThat(allowed.status()).isEqualTo(200);
    check(onlyRowFor(allowed))
        .decision("ALLOW")
        .grantSource("coarse-only")
        .group(UNCONFIGURED_GROUP)
        .derivedRoles("busops")
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    // With no roles in the token the caller has none: the route rule refuses it, as before.
    assertSecurityErrorResponse(noRolesReply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
  }

  // ---- hub routes by the entry's roles
  // ---------------------------------------------------------------

  @Test
  @DisplayName("Roles: hub routes follow the entry's roles and no key binding applies")
  void hubRoutesFollowTheEntrysRoles() {
    String path = SPEC_BASE + "/hub/no-such-subscription";

    // hubops and devops pass the role rule; the subscription does not exist, so 404.
    Reply hubops = get(path, Request.with(noRoles(CALLER)).group(GROUP_THREE));
    Reply devops = get(path, Request.with(noRoles(CALLER)).group(GROUP_TWO));
    // busops does not.
    Reply busops = get(path, Request.with(noRoles(CALLER)).group(GROUP_ONE));
    // g3 holds hubops only: a token that claims busops claims a role the entry lacks.
    Reply overClaim = get(path, Request.with(token(CALLER, "busops")).group(GROUP_THREE));

    assertThat(hubops.status()).as(hubops.shortBody()).isEqualTo(404);
    assertThat(devops.status()).as(devops.shortBody()).isEqualTo(404);
    assertSecurityErrorResponse(busops, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertSecurityErrorResponse(overClaim, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    // g3 has no key at all, and the 404 above is the missing subscription, not a binding.
    assertThat(json(hubops).path("reason").asText()).isEqualTo("INTENT_SPECIFICATION_NOT_FOUND");
  }

  @Test
  @DisplayName("Roles: a hubops entry cannot list specifications")
  void aHubopsEntryCannotList() {
    Reply reply = list(Request.with(noRoles(CALLER)).group(GROUP_THREE));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    check(onlyRowFor(reply)).reason("INSUFFICIENT_ROLE").group("g3").caller(CALLER);
  }

  // ---- the activation field rule on entry roles and on claim roles
  // ----------------------------------

  @Test
  @DisplayName("Roles: the lifecycleStatus rule runs on the entry's roles for a PATCH too")
  void theFieldRuleRunsOnTheEntrysRolesForAPatch() {
    Draft draft = draftOf(SHARED_KEY);

    // g1 holds busops: a body that carries lifecycleStatus is refused, token roles or not.
    Reply refused =
        send(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(noRoles(CALLER))
                .group(GROUP_ONE)
                .ifMatch(draft.etag())
                .body("{\"lifecycleStatus\": \"ACTIVE\"}"));
    // The same caller may patch without the field: the rule is about the field, not the route.
    Reply allowed =
        send(
            HttpMethod.PATCH,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(noRoles(CALLER))
                .group(GROUP_ONE)
                .ifMatch(draft.etag())
                .body("{\"name\": \"Renamed By A Busops Group\"}"));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertThat(allowed.status()).as(allowed.shortBody()).isEqualTo(200);
  }

  @Test
  @DisplayName("Roles: for a group with no entry the claim's roles decide the activation rule")
  void forAnUnconfiguredGroupTheClaimsRolesDecideTheActivationRule() {
    // g2 creates the draft on its bound key; the group with no entry has no binding to meet. The
    // earlier active version is retired first, so the activation writes one row.
    String key = SHARED_KEY;
    retireActiveVersionOf(key, token(CALLER, "devops"), GROUP_TWO);
    Draft draft = draftOf(key);

    Reply refused =
        activateDraftAs(
            token(CALLER, "busops"), UNCONFIGURED_GROUP, draft.draftId(), draft.etag(), key);
    Reply activated =
        activateDraftAs(
            token(CALLER, "devops"), UNCONFIGURED_GROUP, draft.draftId(), draft.etag(), key);

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    check(onlyRowFor(activated))
        .result("SUCCESS")
        .grantSource("coarse-only")
        .group(UNCONFIGURED_GROUP)
        .derivedRoles("devops")
        .tokenRoles("devops");
  }

  // ---- the caller identity stays the token sub
  // -------------------------------------------------------

  @Test
  @DisplayName("Roles: the audit caller identity is the token sub, not the group, on every outcome")
  void theCallerIdentityStaysTheTokenSub() {
    String sub = "service-account-7f3a";
    // The bound key, with its earlier active version retired first, so that the activation meets
    // no earlier active version (and writes one row), whatever the other tests of the shared
    // database have activated.
    String key = SHARED_KEY;
    retireActiveVersionOf(key, token(sub, "devops"), GROUP_TWO);
    Draft draft = draftOf(key);

    Reply success = activateDraftAs(noRoles(sub), GROUP_TWO, draft.draftId(), draft.etag(), key);
    Reply mismatch = list(Request.with(token(sub, "devops")).group(GROUP_ONE));
    Reply roleRefusal = list(Request.with(noRoles(sub)).group(GROUP_THREE));

    assertThat(success.status()).isEqualTo(200);
    for (Reply reply : List.of(success, mismatch, roleRefusal)) {
      IdMsAuditRecord row = onlyRowFor(reply);
      // A row with no group would differ from the caller trivially, so the group is there too.
      assertThat(row.getGroupId()).as("the row carries the group columns").isNotNull();
      assertThat(row.getCallerIdentity()).isEqualTo(sub).isNotEqualTo(row.getGroupId());
    }
  }

  @Test
  @DisplayName(
      "Roles: a second activation leaves the group columns on its own row and none on the retirement")
  void aSecondActivationLeavesTheColumnsOnItsOwnRowAndNoneOnTheRetirement() {
    // The bound key; its earlier active version is retired first, so the first activation below is
    // the first of its lineage and the second one retires exactly that version.
    String key = SHARED_KEY;
    retireActiveVersionOf(key, token(CALLER, "devops"), GROUP_TWO);
    Draft first = draftOf(key);
    Reply firstActivation =
        activateDraftAs(token(CALLER, "devops"), GROUP_TWO, first.draftId(), first.etag(), key);
    assertThat(firstActivation.status()).as(firstActivation.shortBody()).isEqualTo(200);
    Draft second = draftOf(key);

    Reply activated =
        activateDraftAs(noRoles(CALLER), GROUP_TWO, second.draftId(), second.etag(), key);

    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    // One request, two operation rows: the activation, which carries the decision, and the
    // retirement of the earlier active version, the record of an effect, which carries none
    // (ID-AC-062), so it is a governance row. There is no third, decision-only row.
    List<IdMsAuditRecord> rows = rowsFor(activated.correlationId());
    assertThat(rows)
        .extracting(IdMsAuditRecord::getOperation)
        .containsExactlyInAnyOrder(
            "ACTIVATE_SPECIFICATION", "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION");
    for (IdMsAuditRecord row : rows) {
      if ("RETIRE_PREVIOUS_ACTIVE_SPECIFICATION".equals(row.getOperation())) {
        check(row).result("SUCCESS").decision(null).group(null).grantSource(null).caller(CALLER);
        assertThat(row.getDerivedRoles()).as("derived_roles").isNull();
        assertThat(row.getTokenRoles()).as("token_roles").isNull();
        assertThat(row.getPolicyVersion()).as("policy_version").isNull();
        assertThat(row.getPreviousLifecycleStatus()).isEqualTo("ACTIVE");
        assertThat(row.getNewLifecycleStatus()).isEqualTo("RETIRED");
        continue;
      }
      check(row)
          .result("SUCCESS")
          .decision("ALLOW")
          .grantSource("group")
          .group("g2")
          .derivedRoles("devops")
          .tokenRoles()
          .policyVersion(FIXTURE.sha256())
          .caller(CALLER);
    }
  }

  // ---- the application's status
  // ---------------------------------------------------------------------

  @Test
  @DisplayName(
      "Roles: the status reports the filter registered, the rules loaded, enforce and the hash")
  void theStatusReportsTheFilterRegistered() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.ENFORCE);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }
}
