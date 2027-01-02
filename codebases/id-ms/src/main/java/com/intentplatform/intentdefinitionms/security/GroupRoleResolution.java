package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import java.util.Set;

/**
 * The roles the group check derived for a request. {@code derivedRoles} holds lower-case names and
 * is {@code null} when none were derived; {@code grantSource} is {@code group}, {@code platform} or
 * {@code coarse-only}, or {@code null} when none applied; {@code denial} is the reason the request
 * is refused, or {@code null} when it is not; {@code peerIdentity} is the name of a platform
 * entry's {@code peerIdentities} that the caller's token is bound to, or {@code null} for any other
 * caller.
 */
public record GroupRoleResolution(
    Set<String> derivedRoles, String grantSource, GroupReason denial, String peerIdentity) {

  /** A resolution that binds no peer identity. */
  public GroupRoleResolution(Set<String> derivedRoles, String grantSource, GroupReason denial) {
    this(derivedRoles, grantSource, denial, null);
  }
}
