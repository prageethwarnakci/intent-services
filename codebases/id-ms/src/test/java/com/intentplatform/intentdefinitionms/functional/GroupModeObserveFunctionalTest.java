package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Mode {@code observe} (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, tasks
 * 2.3, 2.4 and 2.14; capability {@code id-ms-group-context-filter}, requirement "One mode rule",
 * scenario "Observe never denies"; capability {@code id-ms-group-audit}; ID-AC-031, ID-AC-033;
 * ADR-021 11.5 and 11.6). The application runs with the {@code roles-observe} rules.
 *
 * <p>Under {@code observe} every group decision is computed and audited as the decision that would
 * have been taken and the caller-visible response is exactly what it was before the filter: never a
 * group {@code 400} or {@code 403}, never a {@code 500} or an error page, and a token with no roles
 * is still {@code 403 INSUFFICIENT_ROLE}. Each request writes one record carrying the would-be
 * decision and reason. H2 in PostgreSQL mode: the rows are read from the test database.
 */
class GroupModeObserveFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String CALLER = "observe-mode-caller";

  @Autowired private GroupAuthorizationStatus status;

  private String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  // ---- the inputs that enforce would refuse: today's answer and one would-be record ------------

  static Stream<Arguments> inputsEnforceWouldRefuse() {
    return Stream.of(
        Arguments.of("no header", List.of(), List.of("busops"), "GROUP_CONTEXT_REQUIRED", null),
        Arguments.of(
            "a malformed header",
            List.of("not valid!"),
            List.of("busops"),
            "GROUP_HEADER_MALFORMED",
            null),
        Arguments.of(
            "a one-character header",
            List.of("a"),
            List.of("busops"),
            "GROUP_HEADER_MALFORMED",
            null),
        Arguments.of(
            "a repeated header",
            List.of("g1", "g2"),
            List.of("busops"),
            "GROUP_HEADER_MALFORMED",
            null),
        Arguments.of(
            "a token role outside the entry",
            List.of("g1"),
            List.of("busops", "devops"),
            "GROUP_ROLE_MISMATCH",
            "g1"),
        Arguments.of(
            "a token that names only a role outside the entry",
            List.of("g2"),
            List.of("devops", "hubops"),
            "GROUP_ROLE_MISMATCH",
            "g2"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("inputsEnforceWouldRefuse")
  @DisplayName("Observe: the answer is today's and one record carries the would-be decision")
  void theAnswerIsTodaysAndOneRecordCarriesTheWouldBeDecision(
      String name, List<String> lines, List<String> claim, String wouldBeReason, String group) {
    Reply reply =
        list(
            Request.with(GroupTestTokens.withRoles(claim, CALLER))
                .group(lines.toArray(String[]::new)));

    // Today's answer for a caller that holds busops or devops: the list.
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_").doesNotContain("INTERNAL_ERROR");
    assertThat(reply.header("X-Platform-Extension")).isEqualTo("true");
    check(onlyRowFor(reply))
        .decision("OBSERVE_DENY")
        .reason(wouldBeReason)
        .group(group)
        .tokenRoles(claim.toArray(String[]::new))
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName("Observe: a group with no entry under coarse-only would be allowed, from the token")
  void anUnconfiguredGroupUnderCoarseOnlyWouldBeAllowed() {
    Reply reply = list(Request.with(busops()).group("no-such-group"));

    assertThat(reply.status()).isEqualTo(200);
    check(onlyRowFor(reply))
        .decision("OBSERVE_ALLOW")
        .grantSource("coarse-only")
        .group("no-such-group")
        .derivedRoles("busops")
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName("Observe: a well-formed request of a configured group would be allowed")
  void aConfiguredGroupWouldBeAllowed() {
    Reply reply = list(Request.with(busops()).group("g1"));

    assertThat(reply.status()).isEqualTo(200);
    check(onlyRowFor(reply))
        .decision("OBSERVE_ALLOW")
        .grantSource("group")
        .group("g1")
        .derivedRoles("busops")
        .tokenRoles("busops")
        .result("SUCCESS")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  // ---- roles are not replaced under observe
  // ------------------------------------------------------

  @Test
  @DisplayName("Observe: a configured caller with no token roles is still 403 INSUFFICIENT_ROLE")
  void aTokenWithNoRolesIsStillInsufficientRole() {
    Reply reply = list(Request.with(GroupTestTokens.withEmptyRoles(CALLER)).group("g1"));

    // Today's answer; the entry's roles are applied only under enforce.
    assertThat(reply.status()).isEqualTo(403);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    assertThat(json(reply).path("code").asText()).isEqualTo("FORBIDDEN");
    // The group check has no reason of its own to give, so the one row keeps today's reason.
    IdMsAuditRecord row = onlyRowFor(reply);
    check(row).result("FAILURE").reason("INSUFFICIENT_ROLE").group("g1").caller(CALLER);
    assertThat(roleSet(row.getTokenRoles())).isEmpty();
  }

  @Test
  @DisplayName("Observe: a token with no roles claim at all is also still 403 INSUFFICIENT_ROLE")
  void aTokenWithNoRolesClaimIsStillInsufficientRole() {
    Reply reply = list(Request.with(GroupTestTokens.withoutRolesClaim(CALLER)).group("g2"));

    assertThat(reply.status()).isEqualTo(403);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    check(onlyRowFor(reply)).reason("INSUFFICIENT_ROLE").group("g2");
  }

  @Test
  @DisplayName("Observe: a request the token's roles refuse is refused as before, with one record")
  void aRefusalByTheTokensRolesIsAsBefore() {
    // busops entry, busops token: the claim is inside the entry, so the group check has no reason
    // of its own. The route needs hubops or devops and the token has busops only.
    Reply reply = post(SPEC_BASE + "/hub", Request.with(busops()).group("g1").body("{}"));

    assertThat(reply.status()).isEqualTo(403);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    // With no group reason the one row keeps the operation's reason, as today.
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("OBSERVE_ALLOW")
        .reason("INSUFFICIENT_ROLE")
        .group("g1")
        .tokenRoles("busops");
    assertThat(logs.decisionLines(reply.correlationId()))
        .singleElement()
        .satisfies(
            line ->
                assertThat(line).contains("reasonCode=INSUFFICIENT_ROLE").contains("status=403"));
  }

  @Test
  @DisplayName(
      "Observe: a claim outside the entry that the route refuses is answered as before, with the"
          + " group reason in the row")
  void aRefusalOfAClaimOutsideTheEntryHoldsTheGroupReasonInTheRow() {
    // devops entry, busops token: the claim names a role the entry lacks, so the would-be reason is
    // GROUP_ROLE_MISMATCH. The route needs hubops or devops and the token has busops only, so it
    // is still today's 403 INSUFFICIENT_ROLE.
    Reply reply = post(SPEC_BASE + "/hub", Request.with(busops()).group("g2").body("{}"));

    assertThat(reply.status()).isEqualTo(403);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    // The row holds the group reason (proposal answer 6) and never a second row for the operation.
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("OBSERVE_DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .group("g2")
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256());
    // The log line holds what the row cannot: the operation's own reason and the status it
    // answered.
    assertThat(logs.decisionLines(reply.correlationId()))
        .singleElement()
        .satisfies(
            line ->
                assertThat(line)
                    .contains("decision=OBSERVE_DENY")
                    .contains("reasonCode=GROUP_ROLE_MISMATCH")
                    .contains("status=403")
                    .contains("operationReason=INSUFFICIENT_ROLE"));
  }

  // ---- a state change under observe: today's response, the one success record gains the columns
  // --

  @Test
  @DisplayName(
      "Observe: a successful create is answered as before, on its one row with the columns")
  void aSuccessRecordGainsTheColumnsInsteadOfASecondRow() {
    Reply created = createDraftAs(devops(), "g2", SHARED_KEY);

    assertThat(created.status()).isEqualTo(201);
    assertThat(json(created).path("lifecycleStatus").asText()).isEqualTo("DRAFT");
    IdMsAuditRecord row = onlyRowFor(created);
    check(row)
        .operation("CREATE_SPECIFICATION")
        .result("SUCCESS")
        .decision("OBSERVE_ALLOW")
        .grantSource("group")
        .group("g2")
        .derivedRoles("devops")
        .tokenRoles("devops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertThat(row.getSpecKey()).isEqualTo(SHARED_KEY);
  }

  // ---- observe changes nothing for the routes outside the check ---------------------------------

  @Test
  @DisplayName(
      "Observe: the status reports the filter registered, the rules loaded, the mode, the hash")
  void theStatusReportsTheFilterRegistered() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }

  private static final String SHARED_KEY =
      com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures
          .SHARED_KEY;
}
