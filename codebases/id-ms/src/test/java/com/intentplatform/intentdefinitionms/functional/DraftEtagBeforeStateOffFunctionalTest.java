package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.DraftEtagBeforeStateFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The If-Match-before-state order under group mode {@code off} (ID-AC-113). */
class DraftEtagBeforeStateOffFunctionalTest extends DraftEtagBeforeStateFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, Fixture.ASCII_LOOKUP_OFF);
  }
}
