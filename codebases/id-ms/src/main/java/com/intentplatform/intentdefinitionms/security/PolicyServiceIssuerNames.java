package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Lists as service names the {@code peerIdentities} of the platform entries of the loaded group
 * policy; each platform entry lists exactly one name. The set is empty when no rules file is
 * configured or the loaded file has no entry marked {@code platform: true}, and then every token is
 * verified by the normal decoder. A name that is not listed is always verified by the normal
 * decoder.
 */
@Component
class PolicyServiceIssuerNames implements ServiceIssuerNames {

  private final GroupPolicy policy;

  PolicyServiceIssuerNames(GroupPolicy policy) {
    this.policy = policy;
  }

  @Override
  public Set<String> names() {
    return policy.platformPeerIdentities();
  }
}
