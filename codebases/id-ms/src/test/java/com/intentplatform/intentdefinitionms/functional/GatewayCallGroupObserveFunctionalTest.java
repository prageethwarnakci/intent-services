package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GatewayCallGroupContract;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The group steps of a gateway call (see {@link GatewayCallGroupContract}) in mode {@code observe}.
 */
class GatewayCallGroupObserveFunctionalTest extends GatewayCallGroupContract {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "observe");
  }

  @Override
  protected Mode mode() {
    return Mode.OBSERVE;
  }
}
