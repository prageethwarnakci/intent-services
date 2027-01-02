package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * The group decision record under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.13 and 2.14; capability {@code
 * id-ms-group-audit}; ID-AC-011, ID-AC-028, ID-AC-034; ADR-021 14.1). The application runs with the
 * {@code roles-enforce} rules; the store is healthy in this class, so every request that reaches
 * the group check leaves exactly one row.
 *
 * <p>What is not here: the hide record and the list records, and the evaluated {@code specKey} of a
 * read, need the binding and come with the binding tests (tasks 2.9 to 2.12). The decisions that do
 * not depend on a key are tested with a list, a retrieve by id and a create. H2 in PostgreSQL mode:
 * the rows are read from the test database.
 */
class GroupAuditEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "audit-enforce-caller";

  /**
   * A create with a usable key, which is all a create needs, and a name that validation refuses.
   */
  private static final String BODY_WITH_A_BLANK_NAME =
      "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"\"}";

  private static String token(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), CALLER);
  }

  private String activeSpecificationId() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);
    String draftId = draftIdOf(created);
    Reply activated =
        activateDraftAs(token("devops"), GROUP_TWO, draftId, created.header("ETag"), SHARED_KEY);
    assertThat(activated.status()).as(activated.shortBody()).isEqualTo(200);
    return json(activated).path("id").asText();
  }

  // ---- one record per checked request
  // ------------------------------------------------------------

  @Test
  @DisplayName("Audit: a read of an existing specification writes one ALLOW decision record")
  void aReadWritesOneDecisionRecord() {
    String specId = activeSpecificationId();

    Reply read = get(SPEC_BASE + "/" + specId, Request.with(token("busops")).group(GROUP_ONE));

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    // A successful read wrote no audit row before; now it writes exactly one, with the decision.
    check(onlyRowFor(read))
        .result("SUCCESS")
        .decision("ALLOW")
        .grantSource("group")
        .group("g1")
        .derivedRoles("busops")
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName("Audit: a successful create has one row, which gains the columns, not a second row")
  void aSuccessRecordGainsTheColumnsInsteadOfASecondRow() {
    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);

    assertThat(created.status()).isEqualTo(201);
    IdMsAuditRecord row = onlyRowFor(created);
    check(row)
        .operation("CREATE_SPECIFICATION")
        .result("SUCCESS")
        .reason("SPECIFICATION_CREATED")
        .decision("ALLOW")
        .grantSource("group")
        .group("g2")
        .derivedRoles("devops")
        .tokenRoles("devops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
    assertThat(row.getSpecKey()).isEqualTo(SHARED_KEY);
  }

  @Test
  @DisplayName(
      "Audit: an allowed request that then fails validation has one row, ALLOW with the operation's reason")
  void anAllowedRequestThatFailsValidationKeepsItsOwnReason() {
    // g2 is bound to the key and holds devops; the name is blank, so validation refuses the body.
    Reply refused =
        post(
            SPEC_BASE, Request.with(token("devops")).group(GROUP_TWO).body(BODY_WITH_A_BLANK_NAME));

    assertThat(refused.status()).isEqualTo(422);
    check(onlyRowFor(refused))
        .result("FAILURE")
        .decision("ALLOW")
        .reason("VALIDATION_FAILED")
        .group("g2")
        .policyVersion(FIXTURE.sha256());
  }

  @Test
  @DisplayName("Audit: a denial has one row, with the group reason in the reason column")
  void aDenialHasOneRowWithTheGroupReason() {
    Reply denied = list(Request.with(token("devops")).group(GROUP_ONE));

    assertSecurityErrorResponse(denied, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    check(onlyRowFor(denied))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .group("g1")
        .tokenRoles("devops")
        .derivedRoles("busops");
  }

  @Test
  @DisplayName(
      "Audit: a group with no entry under coarse-only is recorded with grant source coarse-only")
  void anUnconfiguredGroupIsRecordedAsCoarseOnly() {
    Reply reply = list(Request.with(token("devops")).group(UNCONFIGURED_GROUP));

    assertThat(reply.status()).isEqualTo(200);
    check(onlyRowFor(reply))
        .decision("ALLOW")
        .grantSource("coarse-only")
        .group(UNCONFIGURED_GROUP)
        .derivedRoles("devops")
        .tokenRoles("devops");
  }

  // ---- a missing, malformed or repeated header
  // ---------------------------------------------------

  @Test
  @DisplayName("Audit: a missing header writes group_id null with GROUP_CONTEXT_REQUIRED")
  void aMissingHeaderIsRecorded() {
    Reply reply = list(Request.with(token("busops")));

    check(onlyRowFor(reply))
        .decision("DENY")
        .reason("GROUP_CONTEXT_REQUIRED")
        .group(null)
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256());
  }

  @Test
  @DisplayName(
      "Audit: a malformed or repeated header stores group_id null and no part of the raw value")
  void aMalformedOrRepeatedHeaderStoresNoRawValue() {
    String malformed = "evil actor=1 decision=ALLOW";
    Reply malformedReply = list(Request.with(token("busops")).group(malformed));
    Reply repeatedReply =
        list(Request.with(token("busops")).group("raw-marker-one", "raw-marker-two"));

    for (Reply reply : List.of(malformedReply, repeatedReply)) {
      IdMsAuditRecord row = onlyRowFor(reply);
      check(row).decision("DENY").reason("GROUP_HEADER_MALFORMED").group(null);
      assertThat(everythingStoredIn(row))
          .doesNotContain("evil")
          .doesNotContain("actor")
          .doesNotContain("raw-marker");
    }
  }

  @Test
  @DisplayName(
      "Audit: a roles claim longer than its column is stored cut at 256, the answer unchanged")
  void anOverLongRolesClaimIsStoredCutAtTheColumnLength() {
    List<String> claim = new ArrayList<>(List.of("busops"));
    for (int i = 0; i < 100; i++) {
      claim.add("extra-role-%03d".formatted(i));
    }

    Reply reply = list(Request.with(GroupTestTokens.withRoles(claim, CALLER)).group(GROUP_ONE));

    // The claim names roles the entry lacks, so the answer is the mismatch it would be anyway.
    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    IdMsAuditRecord row = onlyRowFor(reply);
    String joined = String.join(",", claim);
    assertThat(joined.length()).isGreaterThan(256);
    assertThat(row.getTokenRoles()).hasSize(256);
    // Whatever the order of the joined names, what is stored is a cut of the claim, not the claim.
    for (String part : row.getTokenRoles().split(",")) {
      assertThat(claim).as("a stored part %s", part).anyMatch(role -> role.startsWith(part));
    }
    check(row).decision("DENY").reason("GROUP_ROLE_MISMATCH").group("g1");
  }

  @Test
  @DisplayName("Audit: a token with no roles claim at all stores token_roles as the empty string")
  void aTokenWithNoRolesClaimStoresTheEmptyString() {
    Reply reply = list(Request.with(GroupTestTokens.withoutRolesClaim(CALLER)).group(GROUP_ONE));

    // Under enforce the entry's roles decide, so a caller with no roles of its own is served.
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord row = onlyRowFor(reply);
    assertThat(row.getTokenRoles())
        .as("an absent roles claim is the empty string, not null")
        .isNotNull()
        .isEmpty();
    check(row).decision("ALLOW").group("g1").derivedRoles("busops").caller(CALLER);
  }

  // ---- the structured log line of a decision
  // -----------------------------------------------------

  @Test
  @DisplayName(
      "Log: an allowed read has one decision line with the group, decision, policy and correlation")
  void anAllowedReadHasOneDecisionLine() {
    Reply reply = list(Request.with(token("busops")).group(GROUP_ONE));

    List<String> lines = logs.decisionLines(reply.correlationId());
    assertThat(lines).hasSize(1);
    assertThat(lines.get(0))
        .contains("groupId=g1")
        .contains("decision=ALLOW")
        .contains("policyVersion=" + FIXTURE.sha256())
        .contains("correlationId=" + reply.correlationId())
        .contains("httpMethod=GET")
        .contains("route=" + SPEC_BASE);
  }

  @Test
  @DisplayName("Log: a denial has one decision line with the reason")
  void aDenialHasOneDecisionLineWithTheReason() {
    Reply reply = list(Request.with(token("devops")).group(GROUP_ONE));

    List<String> lines = logs.decisionLines(reply.correlationId());
    assertThat(lines).hasSize(1);
    assertThat(lines.get(0))
        .contains("groupId=g1")
        .contains("decision=DENY")
        .contains("reasonCode=GROUP_ROLE_MISMATCH")
        .contains("policyVersion=" + FIXTURE.sha256())
        .contains("correlationId=" + reply.correlationId());
  }

  @Test
  @DisplayName("Log: a malformed or repeated header is never logged as received")
  void aMalformedGroupIdIsNeverLoggedRaw() {
    Reply malformed = list(Request.with(token("busops")).group("evil actor=1 decision=ALLOW"));
    Reply repeated = list(Request.with(token("busops")).group("raw-marker-one", "raw-marker-two"));

    String everything = String.join("\n", logs.lines());
    assertThat(everything).doesNotContain("evil actor").doesNotContain("raw-marker");
    for (Reply reply : List.of(malformed, repeated)) {
      List<String> lines = logs.decisionLines(reply.correlationId());
      assertThat(lines).hasSize(1);
      assertThat(lines.get(0))
          .contains("decision=DENY")
          .contains("reasonCode=GROUP_HEADER_MALFORMED")
          .doesNotContain("decision=ALLOW");
    }
  }

  @Test
  @DisplayName("Log: a well-formed group id is logged as received")
  void aWellFormedGroupIdIsLoggedAsReceived() {
    Reply reply = list(Request.with(token("busops")).group("Echo-Probe.Group_1"));

    assertThat(reply.status()).isEqualTo(200);
    assertThat(logs.decisionLines(reply.correlationId()))
        .singleElement()
        .satisfies(line -> assertThat(line).contains("groupId=Echo-Probe.Group_1"));
  }

  @Test
  @DisplayName("Log: a request outside the check writes no decision line")
  void aProbeWritesNoDecisionLine() {
    Reply probe = get("/health", Request.with(token("busops")));

    assertThat(probe.status()).isEqualTo(200);
    assertThat(logs.decisionLines(probe.correlationId())).isEmpty();
    assertThat(rowsFor(probe.correlationId())).isEmpty();
  }

  private static String everythingStoredIn(IdMsAuditRecord row) {
    return java.util.stream.Stream.of(
            row.getGroupId(),
            row.getDerivedRoles(),
            row.getTokenRoles(),
            row.getPeerIdentity(),
            row.getDecision(),
            row.getGrantSource(),
            row.getPolicyVersion(),
            row.getReasonCode(),
            row.getResourceId(),
            row.getSpecKey(),
            row.getCallerIdentity(),
            row.getOperation(),
            row.getResult())
        .map(String::valueOf)
        .collect(Collectors.joining("|"));
  }

  @Test
  @DisplayName("Audit: a request that was never authenticated carries no group decision")
  void anUnauthenticatedRequestWritesNoGroupDecision() {
    Reply reply =
        send(HttpMethod.GET, SPEC_BASE + "?offset=0&limit=20", Request.with(null).group("g1"));

    assertThat(reply.status()).isEqualTo(401);
    assertThat(rowsFor(reply.correlationId()))
        .allSatisfy(
            row -> {
              assertThat(row.getDecision()).isNull();
              assertThat(row.getGroupId()).isNull();
            });
    assertThat(logs.decisionLines(reply.correlationId())).isEmpty();
  }
}
