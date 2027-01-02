package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupAuditCommitFailureFunctionalTestBase;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A refused audit write for a state-changing request, mode {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.21, answer 13; see {@link
 * GroupAuditCommitFailureFunctionalTestBase}). The application runs with the {@code roles-enforce}
 * rules and a database of its own.
 */
class GroupAuditCommitFailureEnforceFunctionalTest
    extends GroupAuditCommitFailureFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;
  private static final String DATABASE = "idms-audit-commit-failure-enforce";

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registerPrivateDatabase(registry, DATABASE);
  }

  @AfterAll
  static void dropTheDatabase() {
    dropPrivateDatabase(DATABASE);
  }

  @Override
  protected String allowDecision() {
    return "ALLOW";
  }

  @Override
  protected String policyVersion() {
    return FIXTURE.sha256();
  }

  @Test
  @DisplayName("A denied request is still its governed 403 when the audit table refuses rows")
  void aDeniedRequestIsAnsweredAsWithAHealthyStore() {
    // g1 holds busops only: a token that claims devops is a role mismatch.
    Reply healthy = list(Request.with(devops()).group(GROUP_ONE));
    assertSecurityErrorResponse(healthy, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    check(onlyRowFor(healthy)).decision("DENY").reason("GROUP_ROLE_MISMATCH");
    breakTheAuditStore();

    Reply outage = list(Request.with(devops()).group(GROUP_ONE));

    assertSecurityErrorResponse(outage, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    assertThat(outage.body()).isEqualTo(healthy.body());
    assertThat(rowsFor(outage.correlationId())).as("the store refused the row").isEmpty();
    assertThat(String.join("\n", logs.decisionLines(outage.correlationId())))
        .contains("groupId=g1")
        .contains("decision=DENY")
        .contains("reasonCode=GROUP_ROLE_MISMATCH")
        .contains("policyVersion=" + policyVersion());
  }
}
