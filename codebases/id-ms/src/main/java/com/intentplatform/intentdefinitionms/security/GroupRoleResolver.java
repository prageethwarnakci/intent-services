package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Optional;
import java.util.Set;

/**
 * Derives a caller's roles from its group entry and its token, for every group but a platform one.
 * A seam, for failure injection.
 */
public interface GroupRoleResolver {

  /**
   * @param entry the group's entry, never a platform entry; empty when the policy holds none
   * @param tokenRoles the roles of the token's claim, lower case
   * @param unconfiguredDefault what to do for a group with no entry
   */
  GroupRoleResolution resolve(
      Optional<GroupPolicy.Entry> entry,
      Set<String> tokenRoles,
      GroupPolicy.UnconfiguredDefault unconfiguredDefault);
}
