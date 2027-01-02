package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;

import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceDenyFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ID-AC-011 under the {@code deny} default (ID MS Design Brief section 7.7, {@code derivedRoles}
 * and {@code grantSource}): a group with no entry ends the group check before it resolves roles, so
 * its record holds no derived roles and no grant source. The application runs with the {@code
 * roles-enforce-deny} rules.
 */
class AuditRolesDenyDefaultFunctionalTest extends GroupEnforceDenyFunctionalTestBase {

  /** An expectation that names the exact policy version of the running rules file. */
  private static AuditRowReader.Expect expect(String operation) {
    return AuditRowReader.expect(operation).decidedUnder(FIXTURE.sha256());
  }

  private static final String CALLER = "audit-roles-deny-default-caller";

  @Autowired private JdbcTemplate jdbc;

  @Test
  @DisplayName(
      "ID-AC-011: derived roles and grant source are null for a group with no entry under the deny default")
  void derivedRolesAndGrantSourceAreNullForAGroupWithNoEntry() {
    Reply refused =
        list(
            Request.with(GroupTestTokens.withRoles(List.of("busops"), CALLER))
                .group(UNCONFIGURED_GROUP));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    expect("GET " + SPEC_BASE)
        .caller(CALLER)
        .result("FAILURE", "GROUP_NOT_AUTHORIZED")
        .group(UNCONFIGURED_GROUP, null, "busops", null)
        .decision("DENY", null)
        .matches(new AuditRowReader(jdbc).onlyOfCorrelation(refused.correlationId()));
  }
}
