package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * ADR-021 section 11.1 steps 3 and 5: a configured group's roles are its entry's, and a token that
 * claims a role outside the entry is refused; a group with no entry follows {@code
 * unconfiguredDefault}.
 */
@Component
class EntryGroupRoleResolver implements GroupRoleResolver {

  static final String GROUP = "group";
  static final String COARSE_ONLY = "coarse-only";

  @Override
  public GroupRoleResolution resolve(
      Optional<GroupPolicy.Entry> entry,
      Set<String> tokenRoles,
      GroupPolicy.UnconfiguredDefault unconfiguredDefault) {
    if (entry.isEmpty()) {
      if (unconfiguredDefault == GroupPolicy.UnconfiguredDefault.DENY) {
        return new GroupRoleResolution(null, null, GroupReason.GROUP_NOT_AUTHORIZED);
      }
      return new GroupRoleResolution(tokenRoles, COARSE_ONLY, null);
    }
    if (entry.get().platform()) {
      // A platform entry's roles depend on the service token binding, unchecked here until the
      // next slice, so it fails closed instead of granting them, and until then no values file may
      // hold one. The loader accepts a platform entry with exactly one name, so a rules file can
      // reach this branch: observe logs the failure and goes on, enforce is the governed 500.
      throw new IllegalStateException("A platform group entry cannot be resolved");
    }
    Set<String> entryRoles =
        entry.get().roles().stream()
            .map(role -> role.name().toLowerCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());
    GroupReason denial =
        entryRoles.containsAll(tokenRoles) ? null : GroupReason.GROUP_ROLE_MISMATCH;
    return new GroupRoleResolution(entryRoles, GROUP, denial);
  }
}
