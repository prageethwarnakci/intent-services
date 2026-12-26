package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * The reason column and the log line when a group reason and the operation's own failure meet in
 * one request, under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.13 and 2.14; capability {@code
 * id-ms-group-audit}, requirement "The reason column holds the group reason when the request has
 * one"; proposal answer 6; ADR-021 14.1 "reasonCode"). The application runs with the {@code
 * roles-observe} rules.
 *
 * <p>When the request has a group reason (here the would-be reason of {@code observe}), {@code
 * reason_code} holds it and the structured log line holds the operation's own reason and result;
 * otherwise the column holds the operation's reason as it does today. There is never a second row.
 * The two scenarios that need the key binding (an unbound create that then fails validation, a
 * hidden draft replace without {@code If-Match}) are in the binding tests (tasks 2.8 and 2.12).
 */
class GroupAuditObserveFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String CALLER = "audit-observe-caller";

  /**
   * A create with a usable key, which is all a create needs, and a name that validation refuses.
   */
  private static final String BODY_WITH_A_BLANK_NAME =
      "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"\"}";

  private static String token(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), CALLER);
  }

  @Test
  @DisplayName(
      "Observe: a would-be role mismatch that then fails validation keeps the group reason")
  void aWouldBeMismatchThatThenFailsValidationKeepsTheGroupReason() {
    // g1 holds busops, the token claims devops too: a would-be GROUP_ROLE_MISMATCH. The token's
    // devops lets the request through as before, and the name is blank, so it is a 422.
    Reply reply =
        post(
            SPEC_BASE,
            Request.with(token("busops", "devops")).group(GROUP_ONE).body(BODY_WITH_A_BLANK_NAME));

    assertThat(reply.status()).isEqualTo(422);
    assertThat(json(reply).path("reason").asText()).isEqualTo("VALIDATION_FAILED");
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("OBSERVE_DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .group("g1")
        .policyVersion(FIXTURE.sha256());
    // The log line holds what the row cannot: the operation's own reason and result.
    assertThat(logs.decisionLines(reply.correlationId()))
        .singleElement()
        .satisfies(line -> assertThat(line).contains("VALIDATION_FAILED").contains("422"));
  }

  @Test
  @DisplayName("Observe: a request with no header that then lacks If-Match keeps the group reason")
  void aMissingHeaderThatThenLacksIfMatchKeepsTheGroupReason() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);

    // No x-group-id (the would-be GROUP_CONTEXT_REQUIRED) and no If-Match: today's 428.
    Reply reply =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draftId,
            Request.with(token("devops"))
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Renamed\"}"));

    assertThat(reply.status()).isEqualTo(428);
    assertThat(json(reply).path("reason").asText()).isEqualTo("IF_MATCH_REQUIRED");
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("OBSERVE_DENY")
        .reason("GROUP_CONTEXT_REQUIRED")
        .group(null);
    assertThat(logs.decisionLines(reply.correlationId()))
        .singleElement()
        .satisfies(line -> assertThat(line).contains("IF_MATCH_REQUIRED").contains("428"));
  }

  @Test
  @DisplayName("Observe: with no group reason the column holds the operation's reason, as today")
  void withNoGroupReasonTheColumnHoldsTheOperationsReason() {
    Reply reply =
        post(
            SPEC_BASE, Request.with(token("devops")).group(GROUP_TWO).body(BODY_WITH_A_BLANK_NAME));

    assertThat(reply.status()).isEqualTo(422);
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("OBSERVE_ALLOW")
        .reason("VALIDATION_FAILED")
        .group("g2");
  }

  @Test
  @DisplayName("Observe: an over-long roles claim is stored cut at 256 and the answer is unchanged")
  void anOverLongRolesClaimIsStoredCutAndTheAnswerIsUnchanged() {
    List<String> claim = new ArrayList<>(List.of("busops"));
    for (int i = 0; i < 100; i++) {
      claim.add("extra-role-%03d".formatted(i));
    }

    Reply reply = list(Request.with(GroupTestTokens.withRoles(claim, CALLER)).group(GROUP_ONE));

    // Today's answer: busops is among the roles, so the list is served.
    assertThat(reply.status()).isEqualTo(200);
    IdMsAuditRecord row = onlyRowFor(reply);
    assertThat(row.getTokenRoles()).hasSize(256);
    check(row).decision("OBSERVE_DENY").reason("GROUP_ROLE_MISMATCH").group("g1");
  }

  @Test
  @DisplayName("Observe: a token with no roles claim at all stores token_roles as the empty string")
  void aTokenWithNoRolesClaimStoresTheEmptyString() {
    Reply reply = list(Request.with(GroupTestTokens.withoutRolesClaim(CALLER)).group(GROUP_ONE));

    // Under observe the token's roles still decide, and this token has none.
    assertThat(reply.status()).isEqualTo(403);
    IdMsAuditRecord row = onlyRowFor(reply);
    assertThat(row.getTokenRoles())
        .as("an absent roles claim is the empty string, not null")
        .isNotNull()
        .isEmpty();
    check(row).group("g1").caller(CALLER);
  }

  @Test
  @DisplayName("Observe: a malformed or repeated header stores group_id null and no raw value")
  void aMalformedOrRepeatedHeaderStoresNoRawValue() {
    Reply malformed = list(Request.with(token("busops")).group("evil actor=1"));
    Reply repeated = list(Request.with(token("busops")).group("raw-marker-one", "raw-marker-two"));

    for (Reply reply : List.of(malformed, repeated)) {
      assertThat(reply.status()).isEqualTo(200);
      IdMsAuditRecord row = onlyRowFor(reply);
      check(row).decision("OBSERVE_DENY").reason("GROUP_HEADER_MALFORMED").group(null);
      assertThat(String.valueOf(row.getReasonCode()) + row.getDerivedRoles() + row.getTokenRoles())
          .doesNotContain("evil")
          .doesNotContain("raw-marker");
    }
    assertThat(String.join("\n", logs.lines()))
        .doesNotContain("evil actor")
        .doesNotContain("raw-marker");
  }

  @Test
  @DisplayName("Observe: the decision line of a read names the would-be decision")
  void theDecisionLineNamesTheWouldBeDecision() {
    Reply reply = list(Request.with(token("busops")).group(GROUP_ONE));

    assertThat(logs.decisionLines(reply.correlationId()))
        .singleElement()
        .satisfies(
            line ->
                assertThat(line)
                    .contains("groupId=g1")
                    .contains("decision=OBSERVE_ALLOW")
                    .contains("policyVersion=" + FIXTURE.sha256()));
  }
}
