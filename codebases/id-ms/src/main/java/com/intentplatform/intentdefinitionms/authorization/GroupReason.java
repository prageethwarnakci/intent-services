package com.intentplatform.intentdefinitionms.authorization;

/**
 * The reasons the group check gives for a refusal (ADR-021 section 11). The constant name is the
 * reason code in the error body, the audit record and the log line.
 */
public enum GroupReason {
  /** An authenticated request carried no {@code x-group-id}. */
  GROUP_CONTEXT_REQUIRED,
  /** The header was repeated, empty or outside the group id syntax. */
  GROUP_HEADER_MALFORMED,
  /**
   * The group has no entry and the rules file says {@code deny}, its platform entry is not bound to
   * the token, or a create names a key outside the group's keys.
   */
  GROUP_NOT_AUTHORIZED,
  /** The token claims a role the group's entry does not hold. */
  GROUP_ROLE_MISMATCH,
  /**
   * An existing specification's key is outside the group's keys. It is the reason of a hide, which
   * is answered as an unknown id ({@code 404}), never as a refusal.
   */
  NOT_BOUND
}
