package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.support.GroupUniqueIdFixtures.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupUniqueIdFunctionalTestBase;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A new lineage never shares an id with another specKey, mode {@code enforce} (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, task 2.22, ID-AC-043; see {@link
 * GroupUniqueIdFunctionalTestBase}). The application runs with the {@code unique-id-enforce} rules:
 * {@code uid1} is bound to the first key of each pair and {@code uid2} to the second.
 */
class GroupUniqueIdEnforceFunctionalTest extends GroupUniqueIdFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    Mode.ENFORCE.registerRulesPath(registry);
  }

  @Override
  protected Mode mode() {
    return Mode.ENFORCE;
  }
}
