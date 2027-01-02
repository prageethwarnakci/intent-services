package com.intentplatform.intentdefinitionms.functional;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.ProbeMethodContract;

/** Methods other than GET on a probe (see {@link ProbeMethodContract}) in mode {@code observe}. */
class ProbeMethodObserveFunctionalTest extends GroupObserveFunctionalTestBase
    implements ProbeMethodContract {

  @Override
  public Mode mode() {
    return Mode.OBSERVE;
  }
}
