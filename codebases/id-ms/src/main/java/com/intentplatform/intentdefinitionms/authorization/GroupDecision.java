package com.intentplatform.intentdefinitionms.authorization;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/**
 * What the group check decided for one request, placed on the request for the audit service and the
 * service layer (ADR-021 section 14.1).
 *
 * <p>{@code groupId} is the value as received when it matches the group id syntax, else {@code
 * null}: a malformed or repeated value goes no further than the filter. The role sets hold
 * lower-case names; {@code peerIdentity} is the listed name the service token of a platform group
 * is bound to, or {@code null}; {@code derivedRoles} is {@code null} when no roles were derived,
 * and {@code tokenRoles} is the token's roles claim (empty when it has none). {@code decision} is
 * {@code ALLOW}, {@code HIDE} or {@code DENY}, with the {@code OBSERVE_} prefix under {@code
 * observe}. {@code reason} is the group reason the request has, or {@code null} when the group
 * check gives none.
 *
 * <p>The binding adds to the decision of a request as it evaluates a key: {@code specKey} is the
 * key it evaluated, {@code *} when the group's wildcard matched it, or {@code null} when none was
 * (an id that no row holds, a list), and {@code visibleCount} is the number of rows a filtered list
 * shows across all pages, or {@code null} for any other request. A decision is immutable; the
 * binding replaces it on the request.
 */
public record GroupDecision(
    String groupId,
    Set<String> derivedRoles,
    Set<String> tokenRoles,
    String peerIdentity,
    String decision,
    String grantSource,
    String policyVersion,
    GroupReason reason,
    String specKey,
    Long visibleCount) {

  /** The request attribute that holds the decision of a checked request. */
  public static final String REQUEST_ATTRIBUTE = GroupDecision.class.getName();

  public GroupDecision {
    derivedRoles = sorted(derivedRoles);
    tokenRoles = sorted(tokenRoles);
  }

  /** A decision of the group check, before the binding has evaluated any key. */
  public GroupDecision(
      String groupId,
      Set<String> derivedRoles,
      Set<String> tokenRoles,
      String peerIdentity,
      String decision,
      String grantSource,
      String policyVersion,
      GroupReason reason) {
    this(
        groupId,
        derivedRoles,
        tokenRoles,
        peerIdentity,
        decision,
        grantSource,
        policyVersion,
        reason,
        null,
        null);
  }

  /** This decision, with {@code key} as the key the binding evaluated. */
  public GroupDecision withSpecKey(String key) {
    return new GroupDecision(
        groupId,
        derivedRoles,
        tokenRoles,
        peerIdentity,
        decision,
        grantSource,
        policyVersion,
        reason,
        key,
        visibleCount);
  }

  /** This decision, with {@code count} as the visible count of a filtered list. */
  public GroupDecision withVisibleCount(long count) {
    return new GroupDecision(
        groupId,
        derivedRoles,
        tokenRoles,
        peerIdentity,
        decision,
        grantSource,
        policyVersion,
        reason,
        specKey,
        count);
  }

  /**
   * This decision, with the verdict of the binding in place of {@code decision} and {@code reason}.
   */
  public GroupDecision withVerdict(String newDecision, GroupReason newReason) {
    return new GroupDecision(
        groupId,
        derivedRoles,
        tokenRoles,
        peerIdentity,
        newDecision,
        grantSource,
        policyVersion,
        newReason,
        specKey,
        visibleCount);
  }

  // Sorted, so the joined role strings of an audit row do not depend on hash order.
  private static Set<String> sorted(Set<String> roles) {
    return roles == null ? null : Collections.unmodifiableSet(new TreeSet<>(roles));
  }
}
