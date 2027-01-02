package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupBindingFixtures;
import com.intentplatform.intentdefinitionms.functional.support.DraftEtagBeforeStateFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The If-Match-before-state order under group mode {@code enforce} (ID-AC-113). */
class DraftEtagBeforeStateEnforceFunctionalTest extends DraftEtagBeforeStateFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupBindingFixtures.registerRulesPath(registry);
  }
}
