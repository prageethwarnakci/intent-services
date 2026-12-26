package com.intentplatform.intentdefinitionms.authorization;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The one immutable group authorisation policy an instance holds for its whole life (ADR-021
 * sections 6.2 to 6.4). Built once by {@link GroupRulesLoader}; nothing reads the rules file again.
 *
 * <p>Every {@link List} and {@link Set} the policy returns is unmodifiable and never {@code null},
 * and the policy keeps no reference into the parsed tree it was built from.
 */
public final class GroupPolicy {

  /** The rules file {@code mode}: {@code off}, {@code observe}, {@code enforce}. */
  public enum Mode {
    OFF,
    OBSERVE,
    ENFORCE
  }

  /** The rules file {@code unconfiguredDefault}: {@code coarse-only} or {@code deny}. */
  public enum UnconfiguredDefault {
    COARSE_ONLY,
    DENY
  }

  /** The roles a group may hold: {@code busops}, {@code devops}, {@code hubops}. */
  public enum Role {
    BUSOPS,
    DEVOPS,
    HUBOPS
  }

  /**
   * One group entry. {@code groupId} is the lower-case id as written in the file; {@code
   * specifications}, {@code intents} and {@code peerIdentities} hold the keys exactly as written
   * (the wildcard stays {@code "*"}) and are empty, not {@code null}, when omitted. The {@code
   * peerIdentities} of a platform entry hold exactly one ServiceAccount name, the calling
   * service's; {@link GroupRulesLoader} refuses a platform entry whose list is missing, empty or
   * longer.
   */
  public record Entry(
      String groupId,
      Set<Role> roles,
      List<String> specifications,
      List<String> intents,
      boolean platform,
      List<String> peerIdentities) {

    public Entry {
      roles = unmodifiableCopy(roles);
      specifications = specifications == null ? List.of() : List.copyOf(specifications);
      intents = intents == null ? List.of() : List.copyOf(intents);
      peerIdentities = peerIdentities == null ? List.of() : List.copyOf(peerIdentities);
    }

    private static Set<Role> unmodifiableCopy(Set<Role> roles) {
      EnumSet<Role> copy = EnumSet.noneOf(Role.class);
      if (roles != null) {
        copy.addAll(roles);
      }
      return Collections.unmodifiableSet(copy);
    }
  }

  private final Mode mode;
  private final UnconfiguredDefault unconfiguredDefault;
  private final String policyVersion;
  private final Map<String, Entry> entries;
  private final Set<String> platformPeerIdentities;

  GroupPolicy(
      Mode mode,
      UnconfiguredDefault unconfiguredDefault,
      String policyVersion,
      Map<String, Entry> entries) {
    this.mode = mode;
    this.unconfiguredDefault = unconfiguredDefault;
    this.policyVersion = policyVersion;
    this.entries = Map.copyOf(entries);
    this.platformPeerIdentities =
        this.entries.values().stream()
            .filter(Entry::platform)
            .flatMap(entry -> entry.peerIdentities().stream())
            .collect(Collectors.toUnmodifiableSet());
  }

  public Mode mode() {
    return mode;
  }

  public UnconfiguredDefault unconfiguredDefault() {
    return unconfiguredDefault;
  }

  /**
   * The policy version: the {@code sha256} of the rules file bytes as mounted, as 64 lower-case
   * hexadecimal characters with no prefix. An instance with no rules file reports the {@code
   * sha256} of zero bytes, which no loadable file has.
   */
  public String policyVersion() {
    return policyVersion;
  }

  /**
   * Looks a group up by the received value lower-cased by {@link GroupIdSyntax#lowerCaseAscii}
   * (ASCII letters only, so a non-ASCII look-alike never resolves); empty when the policy holds no
   * such entry.
   */
  public Optional<Entry> resolve(String receivedGroupId) {
    if (receivedGroupId == null) {
      return Optional.empty();
    }
    return Optional.ofNullable(entries.get(GroupIdSyntax.lowerCaseAscii(receivedGroupId)));
  }

  /**
   * The {@code peerIdentities} of every platform entry, which are the service names whose tokens
   * the service decoder verifies. An entry that is not a platform entry contributes nothing. Empty
   * when the policy holds no platform entry. Computed once when the policy is built.
   */
  public Set<String> platformPeerIdentities() {
    return platformPeerIdentities;
  }
}
