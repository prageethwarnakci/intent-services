package com.intentplatform.intentdefinitionms.authorization;

/**
 * What other start-up checks and tests can ask about group authorisation: whether the group-context
 * filter is registered in the security chain, whether the rules file was read and validated, the
 * mode in force and the policy version. It is an in-process holder, not an HTTP route.
 *
 * <p>The rules facts, the mode and the policy version are fixed when the bean is created from the
 * one {@link GroupPolicy}, so any bean that reads the status finds them already filled. The filter
 * registration is marked once by whatever registers the filter.
 */
public final class GroupAuthorizationStatus {

  private final boolean rulesLoaded;
  private final GroupPolicy.Mode mode;
  private final String policyVersion;
  private volatile boolean filterRegistered;

  GroupAuthorizationStatus(GroupPolicy policy, boolean rulesLoaded) {
    this.rulesLoaded = rulesLoaded;
    this.mode = policy.mode();
    this.policyVersion = policy.policyVersion();
  }

  /** Whether the group-context filter has been registered in the security chain. */
  public boolean filterRegistered() {
    return filterRegistered;
  }

  /** Whether a rules path is set and the file it names was read and validated. */
  public boolean rulesLoaded() {
    return rulesLoaded;
  }

  /** The mode in force: {@code OFF} when no rules path is set. */
  public GroupPolicy.Mode mode() {
    return mode;
  }

  /** The policy version: the {@code sha256} of the rules file, or of zero bytes with no file. */
  public String policyVersion() {
    return policyVersion;
  }

  /** Records that the group-context filter is registered. Marking again changes nothing. */
  public void markFilterRegistered() {
    filterRegistered = true;
  }

  /**
   * The check a start-up guard makes to require group authorisation: it passes when the filter is
   * registered and the rules are loaded, in any mode, and otherwise fails naming what is missing.
   */
  public void requireGroupAuthorization() {
    if (filterRegistered && rulesLoaded) {
      return;
    }
    throw new IllegalStateException(
        "Group authorization is required but missing: the group-context filter is "
            + (filterRegistered ? "registered" : "not registered")
            + " and the group rules are "
            + (rulesLoaded ? "loaded" : "not loaded")
            + ".");
  }
}
