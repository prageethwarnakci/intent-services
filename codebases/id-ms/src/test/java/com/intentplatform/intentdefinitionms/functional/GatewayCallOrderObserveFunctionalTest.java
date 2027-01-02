package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.GatewayCallOrderContract;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The order of the checks of a gateway call in group mode {@code observe} (issue 1774, step 6;
 * ID-AC-113): the same as in every other mode.
 */
class GatewayCallOrderObserveFunctionalTest extends GatewayCallOrderContract {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerGatewayRules(registry, "observe");
  }
}
