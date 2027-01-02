package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.ProbeMethodContract;

/** Methods other than GET on a probe (see {@link ProbeMethodContract}) in mode {@code off}. */
class ProbeMethodOffFunctionalTest extends GroupOffFunctionalTestBase
    implements ProbeMethodContract {

  @Override
  public Mode mode() {
    return Mode.OFF;
  }
}
