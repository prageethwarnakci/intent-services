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
 * unconfiguredDefault}. A platform entry is not resolved here: see {@link GroupContextFilter}.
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
      // A platform entry is honoured only for a service token bound to it, and this resolver does
      // not see the token. The group-context filter checks the binding and resolves these roles
      // itself, so an entry that arrives here was not checked: fail closed.
      throw new IllegalStateException("A platform group entry cannot be resolved");
    }
    Set<String> entryRoles = roleNamesOf(entry.get());
    GroupReason denial =
        entryRoles.containsAll(tokenRoles) ? null : GroupReason.GROUP_ROLE_MISMATCH;
    return new GroupRoleResolution(entryRoles, GROUP, denial);
  }

  /** The entry's roles as lower-case names, the form the token's roles are compared in. */
  static Set<String> roleNamesOf(GroupPolicy.Entry entry) {
    return entry.roles().stream()
        .map(role -> role.name().toLowerCase(Locale.ROOT))
        .collect(Collectors.toUnmodifiableSet());
  }
}
