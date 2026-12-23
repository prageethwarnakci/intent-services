package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.GroupAuditPathBoundsContract;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;

/**
 * The record and the log lines of an unusual request path (see {@link
 * GroupAuditPathBoundsContract}) in mode {@code enforce}.
 */
class GroupAuditPathBoundsEnforceFunctionalTest extends GroupInjectionEnforceFunctionalTestBase
    implements GroupAuditPathBoundsContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }
}
