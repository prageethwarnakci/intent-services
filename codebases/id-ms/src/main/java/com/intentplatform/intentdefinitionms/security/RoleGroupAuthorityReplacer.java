package com.intentplatform.intentdefinitionms.security;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
class RoleGroupAuthorityReplacer implements GroupAuthorityReplacer {

  @Override
  public JwtAuthenticationToken replace(JwtAuthenticationToken authentication, Set<String> roles) {
    List<GrantedAuthority> authorities =
        roles.stream()
            .<GrantedAuthority>map(
                role -> new SimpleGrantedAuthority("ROLE_" + role.toUpperCase(Locale.ROOT)))
            .toList();
    JwtAuthenticationToken replaced =
        new JwtAuthenticationToken(
            authentication.getToken(), authorities, authentication.getName());
    replaced.setDetails(authentication.getDetails());
    return replaced;
  }
}
