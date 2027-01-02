package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.Mode;
import com.intentplatform.intentdefinitionms.functional.support.DraftEtagBeforeStateFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The If-Match-before-state order under group mode {@code observe} (ID-AC-113). */
class DraftEtagBeforeStateObserveFunctionalTest extends DraftEtagBeforeStateFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    Mode.OBSERVE.registerRulesPath(registry);
  }
}
