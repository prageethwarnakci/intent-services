package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.GroupChainFailureContract;
import com.intentplatform.intentdefinitionms.functional.support.GroupChainProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import org.springframework.context.annotation.Import;

/**
 * The decision record when the chain throws after an allowed check (see {@link
 * GroupChainFailureContract}) in mode {@code observe}.
 */
@Import(GroupChainProbe.Config.class)
class GroupChainFailureObserveFunctionalTest extends GroupObserveFunctionalTestBase
    implements GroupChainFailureContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }

  @Override
  public String allowDecision() {
    return "OBSERVE_ALLOW";
  }
}
