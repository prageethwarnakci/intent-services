package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.functional.support.GroupOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPermittedRoutesContract;

/**
 * The routes the group check skips and the routes the rules permit (see {@link
 * GroupPermittedRoutesContract}) in mode {@code off}.
 */
class GroupPermittedRoutesOffFunctionalTest extends GroupOffFunctionalTestBase
    implements GroupPermittedRoutesContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }

  @Override
  public Mode mode() {
    return Mode.OFF;
  }
}
