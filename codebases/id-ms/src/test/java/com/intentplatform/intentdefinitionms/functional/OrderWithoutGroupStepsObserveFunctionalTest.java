package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.OrderWithoutGroupStepsContract;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The order of the checks of a token call under group mode {@code observe}: the order of group mode
 * enforce without the group steps (issue 1774, step 6; ID-AC-113).
 */
class OrderWithoutGroupStepsObserveFunctionalTest extends OrderWithoutGroupStepsContract {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "observe");
  }
}
