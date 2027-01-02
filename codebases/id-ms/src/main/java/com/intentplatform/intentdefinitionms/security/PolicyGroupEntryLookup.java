package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
class PolicyGroupEntryLookup implements GroupEntryLookup {

  private final GroupPolicy policy;

  PolicyGroupEntryLookup(GroupPolicy policy) {
    this.policy = policy;
  }

  @Override
  public Optional<GroupPolicy.Entry> find(String receivedGroupId) {
    return policy.resolve(receivedGroupId);
  }
}
