package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupAuditCommitFailureFunctionalTestBase;
import org.junit.jupiter.api.AfterAll;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A refused audit write for a state-changing request, mode {@code off} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.21, answer 13; see {@link
 * GroupAuditCommitFailureFunctionalTestBase}). The application runs with the {@code roles-off}
 * rules and a database of its own.
 */
class GroupAuditCommitFailureOffFunctionalTest extends GroupAuditCommitFailureFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_OFF;
  private static final String DATABASE = "idms-audit-commit-failure-off";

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
    return null;
  }

  @Override
  protected String policyVersion() {
    return FIXTURE.sha256();
  }
}
