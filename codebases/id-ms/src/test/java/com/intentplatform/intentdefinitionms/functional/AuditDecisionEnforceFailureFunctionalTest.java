package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A failed group check of a token call under group mode {@code enforce} (ID-AC-122 (i); ID MS
 * Specification section 3.18, "A server error"): the request is answered {@code 500} and its one
 * failure record has no decision and no group fields, because the check then has no outcome, and
 * holds the server error's own reason. The application runs with the {@code roles-enforce} rules
 * and the failure injection doubles. The create of the same case is {@code
 * GroupFilterFailureInjectionEnforceFunctionalTest}.
 */
class AuditDecisionEnforceFailureFunctionalTest extends GroupInjectionEnforceFunctionalTestBase {

  /** An expectation that names the exact policy version of the running rules file. */
  private static AuditRowReader.Expect expect(String operation) {
    return AuditRowReader.expect(operation).decidedUnder(FIXTURE.sha256());
  }

  private static final String CALLER = "audit-decision-enforce-failure-caller";

  @Autowired private JdbcTemplate jdbc;

  @ParameterizedTest(name = "a failure in the {0}")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION", "AUTHORITY_REPLACEMENT"})
  @DisplayName(
      "ID-AC-122 (i): under enforce, a failed group check of a token call has no decision and no group fields")
  void aFailedGroupCheckOfATokenCallHasNoDecision(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply failed =
        list(Request.with(GroupTestTokens.withRoles(List.of("busops"), CALLER)).group(GROUP_ONE));

    assertSecurityErrorResponse(failed, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(GroupFailureInjection.reached(stage)).isPositive();
    expect("GET " + SPEC_BASE)
        .caller(CALLER)
        .result("FAILURE", "UNEXPECTED_ERROR")
        .matches(new AuditRowReader(jdbc).onlyOfCorrelation(failed.correlationId()));
  }
}
