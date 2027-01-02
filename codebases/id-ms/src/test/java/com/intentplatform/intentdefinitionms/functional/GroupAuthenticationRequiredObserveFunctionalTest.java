package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.GroupAuthenticationRequiredContract;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import org.springframework.context.annotation.Import;

/**
 * A request answered 401 after an allowed group check writes no audit record (see {@link
 * GroupAuthenticationRequiredContract}) in mode {@code observe}.
 */
@Import(GroupAuthenticationRequiredContract.Config.class)
class GroupAuthenticationRequiredObserveFunctionalTest extends GroupObserveFunctionalTestBase
    implements GroupAuthenticationRequiredContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }

  @Override
  public String allowDecision() {
    return "OBSERVE_ALLOW";
  }
}
