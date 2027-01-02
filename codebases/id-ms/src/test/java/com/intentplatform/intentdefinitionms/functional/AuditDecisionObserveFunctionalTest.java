package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader;
import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader.Row;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.time.Duration;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The {@code decision} of a token call under group mode {@code observe} (ID-AC-122 (h), (i); ID MS
 * Design Brief section 7.7, {@code decision}): a request the group check passes and the role rule
 * refuses holds {@code OBSERVE_ALLOW}; a request whose group check itself fails has no decision and
 * no group fields, because the check then has no outcome, and it proceeds as it would with group
 * checks off (ID MS Specification section 3.15, "Failure responses"). The application runs with the
 * {@code roles-observe} rules and the failure injection doubles.
 */
class AuditDecisionObserveFunctionalTest extends GroupInjectionObserveFunctionalTestBase {

  /** An expectation that names the exact policy version of the running rules file. */
  private static AuditRowReader.Expect expect(String operation) {
    return AuditRowReader.expect(operation).decidedUnder(FIXTURE.sha256());
  }

  private static final String CALLER = "audit-decision-observe-caller";

  @Autowired private JdbcTemplate jdbc;

  private static String token(String role) {
    return GroupTestTokens.withRoles(List.of(role), CALLER);
  }

  private Row onlyRow(Reply reply) {
    AuditRowReader reader = new AuditRowReader(jdbc);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(20))
        .until(() -> !reader.ofCorrelation(reply.correlationId()).isEmpty());
    return reader.onlyOfCorrelation(reply.correlationId());
  }

  @Test
  @DisplayName(
      "ID-AC-122 (h): under observe, a request the group check passes and the role rule refuses holds OBSERVE_ALLOW")
  void anInsufficientRoleRefusalUnderObserveHoldsObserveAllow() {
    String subscriptionId = "role-refused-" + uniqueKey("hub");

    Reply refused =
        get(SPEC_BASE + "/hub/" + subscriptionId, Request.with(token("busops")).group(GROUP_ONE));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    expect("GET " + SPEC_BASE + "/hub/{id}")
        .resourceId(subscriptionId)
        .caller(CALLER)
        .result("FAILURE", "INSUFFICIENT_ROLE")
        .group(GROUP_ONE, "busops", "busops", null)
        .decision("OBSERVE_ALLOW", "group")
        .matches(onlyRow(refused));
  }

  @ParameterizedTest(name = "a failure in the {0}")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION"})
  @DisplayName(
      "ID-AC-122 (i): under observe, a failed group check of a token call leaves the success record of a create without a decision")
  void aFailedGroupCheckOfATokenCallHasNoDecision(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply created = createDraftAs(token("devops"), GROUP_TWO, SHARED_KEY);

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    assertThat(GroupFailureInjection.reached(stage)).isPositive();
    expect("CREATE_SPECIFICATION")
        .resourceId(json(created).path("draftId").asText())
        .specKey(SHARED_KEY)
        .statuses(null, "DRAFT")
        .caller(CALLER)
        .result("SUCCESS", "SPECIFICATION_CREATED")
        .matches(onlyRow(created));
  }

  @Test
  @DisplayName(
      "ID-AC-122 (i): under observe, a failed group check of a refused token call leaves its failure record without a decision")
  void aFailedGroupCheckOfARefusedTokenCallHasNoDecision() {
    GroupFailureInjection.arm(Stage.ROLE_RESOLUTION);
    String unknown = "id-draft-unknown-" + uniqueKey("observe");

    Reply missing = get(SPEC_BASE + "/draft/" + unknown, Request.with(token("busops")).group("g1"));

    assertThat(missing.status()).as(missing.shortBody()).isEqualTo(404);
    expect("GET " + SPEC_BASE + "/draft/{draftId}")
        .resourceId(unknown)
        .caller(CALLER)
        .result("FAILURE", "INTENT_SPECIFICATION_NOT_FOUND")
        .matches(onlyRow(missing));
  }
}
