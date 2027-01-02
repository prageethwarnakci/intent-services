package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.functional.support.GroupAuditPathBoundsContract;
import com.intentplatform.intentdefinitionms.functional.support.GroupInjectionObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;

/**
 * The record and the log lines of an unusual request path (see {@link
 * GroupAuditPathBoundsContract}) in mode {@code observe}.
 */
class GroupAuditPathBoundsObserveFunctionalTest extends GroupInjectionObserveFunctionalTestBase
    implements GroupAuditPathBoundsContract {

  @Override
  public GroupLogCapture capturedLogs() {
    return logs;
  }
}
