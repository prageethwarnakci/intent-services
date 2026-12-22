package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPermittedRoutesContract;

/**
 * The routes the group check skips and the routes the rules permit (see {@link
 * GroupPermittedRoutesContract}) in mode {@code observe}.
 */
class GroupPermittedRoutesObserveFunctionalTest extends GroupObserveFunctionalTestBase
    implements GroupPermittedRoutesContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }

  @Override
  public Mode mode() {
    return Mode.OBSERVE;
  }
}
