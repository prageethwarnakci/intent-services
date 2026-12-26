package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.GroupChainFailureContract;
import com.intentplatform.intentdefinitionms.functional.support.GroupChainProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import org.springframework.context.annotation.Import;

/**
 * The decision record when the chain throws after an allowed check (see {@link
 * GroupChainFailureContract}) in mode {@code enforce}.
 */
@Import(GroupChainProbe.Config.class)
class GroupChainFailureEnforceFunctionalTest extends GroupEnforceFunctionalTestBase
    implements GroupChainFailureContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }

  @Override
  public String allowDecision() {
    return "ALLOW";
  }
}
