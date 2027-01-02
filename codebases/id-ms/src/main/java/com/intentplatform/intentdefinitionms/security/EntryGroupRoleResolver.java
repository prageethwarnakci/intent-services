package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * ADR-021 section 11.1 steps 3 to 5 and ID MS Specification section 3.15 ("Set by, internal path"
 * and "Roles"): a configured group's roles are its entry's, and a token that claims a role outside
 * the entry is refused; a group with no entry follows {@code unconfiguredDefault}.
 *
 * <p>A platform entry is honoured only for a token bound to it: the token's {@code sub} is listed
 * in the entry's {@code peerIdentities}, its {@code iss} equals its {@code sub}, and its {@code
 * aud} is exactly this service's key. Any other token is {@code GROUP_NOT_AUTHORIZED}, before its
 * roles are looked at, and gets no roles, no grant source and no peer identity. A bound token holds
 * the roles it claims, with grant source {@code platform} and the listed name as its peer identity;
 * a claimed role outside the entry is {@code GROUP_ROLE_MISMATCH}, and a token that claims no role
 * holds none. The entry's roles are never given to a platform caller.
 *
 * <p>A gateway call has no token, so neither {@code unconfiguredDefault} nor a platform binding can
 * apply to it: it holds the roles of an ordinary entry, with grant source {@code group}, and a
 * group with no entry or a platform entry is {@code GROUP_NOT_AUTHORIZED} (ID MS Specification
 * section 3.15, "Modes"; ID-AC-143).
 */
@Component
class EntryGroupRoleResolver implements GroupRoleResolver {

  static final String GROUP = "group";
  static final String PLATFORM = "platform";
  static final String COARSE_ONLY = "coarse-only";

  private final String serviceAudience;

  EntryGroupRoleResolver(ServiceJwtProperties serviceJwtProperties) {
    this.serviceAudience = serviceJwtProperties.audience();
  }

  @Override
  public GroupRoleResolution resolve(
      Optional<GroupPolicy.Entry> entry,
      Caller caller,
      GroupPolicy.UnconfiguredDefault unconfiguredDefault) {
    Set<String> tokenRoles = caller.roles();
    if (entry.isEmpty()) {
      if (unconfiguredDefault == GroupPolicy.UnconfiguredDefault.DENY) {
        return new GroupRoleResolution(null, null, GroupReason.GROUP_NOT_AUTHORIZED);
      }
      return new GroupRoleResolution(tokenRoles, COARSE_ONLY, null);
    }
    Set<String> entryRoles = rolesOf(entry.get());
    if (entry.get().platform()) {
      return resolvePlatform(entry.get(), entryRoles, caller);
    }
    GroupReason denial =
        entryRoles.containsAll(tokenRoles) ? null : GroupReason.GROUP_ROLE_MISMATCH;
    return new GroupRoleResolution(entryRoles, GROUP, denial);
  }

  @Override
  public GroupRoleResolution resolveGatewayCall(Optional<GroupPolicy.Entry> entry) {
    if (entry.isEmpty() || entry.get().platform()) {
      return new GroupRoleResolution(null, null, GroupReason.GROUP_NOT_AUTHORIZED);
    }
    return new GroupRoleResolution(rolesOf(entry.get()), GROUP, null);
  }

  private static Set<String> rolesOf(GroupPolicy.Entry entry) {
    return entry.roles().stream()
        .map(role -> role.name().toLowerCase(Locale.ROOT))
        .collect(Collectors.toUnmodifiableSet());
  }

  private GroupRoleResolution resolvePlatform(
      GroupPolicy.Entry entry, Set<String> entryRoles, Caller caller) {
    if (!isBound(entry, caller)) {
      return new GroupRoleResolution(null, null, GroupReason.GROUP_NOT_AUTHORIZED);
    }
    Set<String> tokenRoles = caller.roles();
    if (!entryRoles.containsAll(tokenRoles)) {
      Set<String> withinEntry =
          tokenRoles.stream().filter(entryRoles::contains).collect(Collectors.toUnmodifiableSet());
      return new GroupRoleResolution(
          withinEntry, PLATFORM, GroupReason.GROUP_ROLE_MISMATCH, caller.subject());
    }
    return new GroupRoleResolution(tokenRoles, PLATFORM, null, caller.subject());
  }

  /**
   * Whether the token is bound to the platform entry. Every comparison is exact: a name in another
   * letter case is another name.
   */
  private boolean isBound(GroupPolicy.Entry entry, Caller caller) {
    String subject = caller.subject();
    return subject != null
        && entry.peerIdentities().contains(subject)
        && subject.equals(caller.issuer())
        && caller.audiences().equals(List.of(serviceAudience));
  }
}
