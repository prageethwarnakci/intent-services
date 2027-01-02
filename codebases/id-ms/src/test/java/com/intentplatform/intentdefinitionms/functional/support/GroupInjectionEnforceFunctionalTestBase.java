package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import org.junit.jupiter.api.AfterEach;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The application started with the {@code roles-enforce} rules. The failure-injection doubles of
 * {@link GroupFailureInjection} are in the context and every stage is disarmed after each test, so
 * a leaked arm cannot fail the next test.
 */
@Import(GroupFailureInjection.Config.class)
public abstract class GroupInjectionEnforceFunctionalTestBase extends GroupFunctionalTestBase {

  /** The rules file this base starts the application with. */
  public static final Fixture FIXTURE = Fixture.ROLES_ENFORCE;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
  }

  @AfterEach
  void disarmInjection() {
    GroupFailureInjection.disarm();
  }
}
