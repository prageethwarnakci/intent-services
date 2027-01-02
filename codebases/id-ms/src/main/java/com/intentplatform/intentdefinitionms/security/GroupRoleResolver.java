package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Derives a caller's roles from its group entry and its token. A seam, for failure injection. */
public interface GroupRoleResolver {

  /**
   * @param entry the group's entry, empty when the policy holds none
   * @param caller the claims of the caller's verified token that the check reads
   * @param unconfiguredDefault what to do for a group with no entry
   */
  GroupRoleResolution resolve(
      Optional<GroupPolicy.Entry> entry,
      Caller caller,
      GroupPolicy.UnconfiguredDefault unconfiguredDefault);

  /**
   * The roles of a gateway call, which has no token: they come from its group's entry only, in
   * every group mode and under either {@code unconfiguredDefault} (ID MS Specification section
   * 3.15, "Modes"). A group with no entry, or a platform entry, is refused.
   *
   * @param entry the group's entry, empty when the policy holds none
   */
  GroupRoleResolution resolveGatewayCall(Optional<GroupPolicy.Entry> entry);

  /**
   * The claims of a verified token that the group check reads: {@code issuer} and {@code subject}
   * as the token holds them ({@code null} when absent), {@code audiences} the values of {@code aud}
   * (empty when absent), and {@code roles} the roles of the token's claim in lower case (empty when
   * it has none).
   */
  record Caller(String issuer, String subject, List<String> audiences, Set<String> roles) {

    public Caller {
      audiences = audiences == null ? List.of() : List.copyOf(audiences);
      roles = roles == null ? Set.of() : Set.copyOf(roles);
    }
  }
}
