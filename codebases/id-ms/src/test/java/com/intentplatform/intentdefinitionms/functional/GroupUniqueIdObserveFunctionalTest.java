package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupUniqueIdFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A new lineage never shares an id with another specKey, mode {@code observe} (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, task 2.22, ID-AC-043; see {@link
 * GroupUniqueIdFunctionalTestBase}). The application runs with the {@code unique-id-observe} rules:
 * {@code uid1} is bound to the first key of each pair and {@code uid2} to the second. Under {@code
 * observe} the binding is only evaluated and logged, so every answer is the one {@code off} gives.
 */
class GroupUniqueIdObserveFunctionalTest extends GroupUniqueIdFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    Mode.OBSERVE.registerRulesPath(registry);
  }

  @Override
  protected Mode mode() {
    return Mode.OBSERVE;
  }
}
