package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.AuditReadOperationFormatFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The operation format of a read record under {@code enforce} (see {@link
 * AuditReadOperationFormatFunctionalTestBase}). The application runs with the {@code roles-enforce}
 * rules.
 */
class AuditReadOperationFormatEnforceFunctionalTest
    extends AuditReadOperationFormatFunctionalTestBase {

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, Fixture.ROLES_ENFORCE);
  }

  @Override
  protected String allowDecision() {
    return "ALLOW";
  }

  @Override
  protected String denyDecision() {
    return "DENY";
  }
}
