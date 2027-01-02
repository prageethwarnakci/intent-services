package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Optional;

/** Finds the rules entry of a group. A seam, so a failure in the lookup can be injected. */
public interface GroupEntryLookup {

  /**
   * The entry for {@code receivedGroupId}, a value that matches the group id syntax; empty when the
   * policy holds none.
   */
  Optional<GroupPolicy.Entry> find(String receivedGroupId);
}
