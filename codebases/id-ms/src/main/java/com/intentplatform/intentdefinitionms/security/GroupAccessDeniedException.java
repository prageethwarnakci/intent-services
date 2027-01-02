package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import org.springframework.security.access.AccessDeniedException;

/**
 * An access denial that carries the group reason, so the access-denied handler can answer it with
 * the reason instead of {@code INSUFFICIENT_ROLE}.
 */
public class GroupAccessDeniedException extends AccessDeniedException {

  private static final long serialVersionUID = 1L;

  private final GroupReason reason;

  public GroupAccessDeniedException(GroupReason reason) {
    super(reason.name());
    this.reason = reason;
  }

  public GroupReason reason() {
    return reason;
  }
}
