package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.AuditReadOperationFormatFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The operation format of a read record under {@code observe} (see {@link
 * AuditReadOperationFormatFunctionalTestBase}). The application runs with the {@code roles-observe}
 * rules, so a read that {@code enforce} would refuse is served and its record carries the {@code
 * OBSERVE_} decision.
 */
class AuditReadOperationFormatObserveFunctionalTest
    extends AuditReadOperationFormatFunctionalTestBase {

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, Fixture.ROLES_OBSERVE);
  }

  @Override
  protected String allowDecision() {
    return "OBSERVE_ALLOW";
  }

  @Override
  protected String denyDecision() {
    return "OBSERVE_DENY";
  }
}
