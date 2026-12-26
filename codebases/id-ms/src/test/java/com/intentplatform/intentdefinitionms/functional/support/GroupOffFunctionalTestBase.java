package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The application started with the {@code roles-off} rules: mode off. Test classes that extend it
 * share one application context, because the rules file is registered by the one method this class
 * declares.
 */
public abstract class GroupOffFunctionalTestBase extends GroupFunctionalTestBase {

  /** The rules file this base starts the application with. */
  public static final Fixture FIXTURE = Fixture.ROLES_OFF;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
  }
}
