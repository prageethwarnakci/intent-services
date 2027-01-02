package com.intentplatform.intentdefinitionms.security;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The authentication of a gateway call on a route at or below {@code /tmf-api/intentManagement/v5}
 * (ID MS Specification section 3.15, Gateway call). It carries the gateway identity, the caller
 * identity and the roles of the group's entry: a gateway call has no token and so no token role.
 *
 * <p>The gateway-call filter creates it with no caller identity and no authority. The group check,
 * which checks a gateway call in every group mode, replaces it: with the caller identity once the
 * group header is read as one well-formed value (the group id in lower case, ID-AC-122 (a)), and
 * with the entry's roles as its authorities once the entry is resolved, so the route rules run on
 * them. The caller identity is the authentication's name, which the audit record keeps.
 */
public final class GatewayCallAuthentication extends AbstractAuthenticationToken {

  private static final long serialVersionUID = 1L;

  private final String gatewayIdentity;
  private final String callerIdentity;

  GatewayCallAuthentication(String gatewayIdentity) {
    this(gatewayIdentity, null, List.of());
  }

  private GatewayCallAuthentication(
      String gatewayIdentity,
      String callerIdentity,
      Collection<? extends GrantedAuthority> authorities) {
    super(authorities);
    this.gatewayIdentity = gatewayIdentity;
    this.callerIdentity = callerIdentity;
    setAuthenticated(true);
  }

  /** Whether the authentication of the current request is a gateway call's. */
  static boolean isCurrent() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication instanceof GatewayCallAuthentication && authentication.isAuthenticated();
  }

  /** This authentication, with {@code groupId} (lower case) as its caller identity. */
  GatewayCallAuthentication withCallerIdentity(String groupId) {
    GatewayCallAuthentication copy =
        new GatewayCallAuthentication(gatewayIdentity, groupId, getAuthorities());
    copy.setDetails(getDetails());
    return copy;
  }

  /** This authentication, with {@code roles} (lower case) as its authorities. */
  GatewayCallAuthentication withRoles(Set<String> roles) {
    List<GrantedAuthority> authorities =
        roles.stream()
            .<GrantedAuthority>map(
                role -> new SimpleGrantedAuthority("ROLE_" + role.toUpperCase(Locale.ROOT)))
            .toList();
    GatewayCallAuthentication copy =
        new GatewayCallAuthentication(gatewayIdentity, callerIdentity, authorities);
    copy.setDetails(getDetails());
    return copy;
  }

  /** The gateway identity, the peer identity of every record of a gateway call. */
  public String gatewayIdentity() {
    return gatewayIdentity;
  }

  /** No credential: the call was recognised by the peer identity its sidecar reports. */
  @Override
  public Object getCredentials() {
    return null;
  }

  /** The gateway identity. */
  @Override
  public Object getPrincipal() {
    return gatewayIdentity;
  }

  /**
   * The caller identity: the {@code x-group-id} value in lower case, or {@code null} while the
   * header has not been read as one well-formed value.
   */
  @Override
  public String getName() {
    return callerIdentity;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof GatewayCallAuthentication that
        && super.equals(that)
        && Objects.equals(callerIdentity, that.callerIdentity);
  }

  @Override
  public int hashCode() {
    return super.hashCode() * 31 + Objects.hashCode(callerIdentity);
  }
}
