package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The role resolver given a {@code platform} entry (issue 1774, step 4; ID MS Specification section
 * 3.15, the header contract row "Set by, internal path" and "Roles"; ID-AC-031, ID-AC-034). A
 * platform entry is honoured only for a token bound to it: its {@code sub} is the entry's peer
 * identity, its {@code iss} equals its {@code sub} and its {@code aud} is exactly this service's
 * key. A token not bound is {@code GROUP_NOT_AUTHORIZED}, before its roles are looked at; a bound
 * token that claims a role outside the entry is {@code GROUP_ROLE_MISMATCH}; a bound token holds
 * the roles it claims, and none when it claims none. The entry's roles are never granted to it.
 */
class EntryGroupRoleResolverPlatformEntryTest {

  private static final String SERVICE_KEY = "id-ms";
  private static final String PEER = "peer-a";

  private final EntryGroupRoleResolver resolver =
      new EntryGroupRoleResolver(new ServiceJwtProperties(SERVICE_KEY));

  private static Optional<GroupPolicy.Entry> platform() {
    return Optional.of(GroupPlatformEntryLookup.platformEntry());
  }

  private static GroupPolicy.Entry ordinaryEntry() {
    return new GroupPolicy.Entry(
        "g1",
        Set.of(GroupPolicy.Role.BUSOPS),
        List.of("shared-slice"),
        List.of(),
        false,
        List.of());
  }

  /** A token of the entry's peer: {@code iss} and {@code sub} the peer, {@code aud} the key. */
  private static GroupRoleResolver.Caller bound(Set<String> roles) {
    return new GroupRoleResolver.Caller(PEER, PEER, List.of(SERVICE_KEY), roles);
  }

  private static GroupRoleResolver.Caller caller(
      String issuer, String subject, List<String> audiences, Set<String> roles) {
    return new GroupRoleResolver.Caller(issuer, subject, audiences, roles);
  }

  // ---- a bound token ----------------------------------------------------------------------------

  @ParameterizedTest(name = "unconfigured default {0}")
  @EnumSource(GroupPolicy.UnconfiguredDefault.class)
  @DisplayName("Bound: the token's roles within the entry, grant source platform, the peer named")
  void aBoundPlatformTokenHoldsItsClaimedRolesWithGrantSourcePlatform(
      GroupPolicy.UnconfiguredDefault unconfiguredDefault) {
    GroupRoleResolution resolution =
        resolver.resolve(platform(), bound(Set.of("busops")), unconfiguredDefault);

    assertThat(resolution.denial()).isNull();
    assertThat(resolution.derivedRoles()).containsExactly("busops");
    assertThat(resolution.grantSource()).isEqualTo("platform");
    assertThat(resolution.peerIdentity()).isEqualTo(PEER);
  }

  @Test
  @DisplayName("Bound: a token with no roles claim holds no role; the entry's roles are not given")
  void aBoundPlatformTokenWithNoRolesClaimHoldsNoRole() {
    GroupRoleResolution resolution =
        resolver.resolve(platform(), bound(Set.of()), GroupPolicy.UnconfiguredDefault.COARSE_ONLY);

    assertThat(resolution.denial()).isNull();
    assertThat(resolution.derivedRoles()).isEmpty();
    assertThat(resolution.grantSource()).isEqualTo("platform");
    assertThat(resolution.peerIdentity()).isEqualTo(PEER);
  }

  @Test
  @DisplayName("Bound: a role outside the entry is GROUP_ROLE_MISMATCH, the peer still named")
  void aTokenClaimingARoleOutsideThePlatformEntryIsGroupRoleMismatch() {
    GroupRoleResolution resolution =
        resolver.resolve(
            platform(),
            bound(Set.of("busops", "devops")),
            GroupPolicy.UnconfiguredDefault.COARSE_ONLY);

    assertThat(resolution.denial()).isEqualTo(GroupReason.GROUP_ROLE_MISMATCH);
    assertThat(resolution.grantSource()).isEqualTo("platform");
    assertThat(resolution.peerIdentity()).isEqualTo(PEER);
    assertThat(resolution.derivedRoles())
        .as("the part of the claim within the entry, never devops")
        .containsExactly("busops");
  }

  @Test
  @DisplayName("Bound: a value that names no role counts as a role outside the entry")
  void aValueThatNamesNoRoleCountsAsARoleOutsideTheEntry() {
    GroupRoleResolution resolution =
        resolver.resolve(
            platform(),
            bound(Set.of("busops", "operator")),
            GroupPolicy.UnconfiguredDefault.COARSE_ONLY);

    assertThat(resolution.denial()).isEqualTo(GroupReason.GROUP_ROLE_MISMATCH);
  }

  // ---- a token not bound ------------------------------------------------------------------------

  static Stream<Arguments> unboundTokens() {
    List<String> key = List.of(SERVICE_KEY);
    return Stream.of(
        Arguments.of("a sub not listed", caller("other-svc", "other-svc", key, Set.of("busops"))),
        Arguments.of("a person's token", caller("https://idp", "alice", key, Set.of("busops"))),
        Arguments.of("a listed sub, iss differs", caller("https://idp", PEER, key, Set.of())),
        Arguments.of("a listed sub, no iss", caller(null, PEER, key, Set.of("busops"))),
        Arguments.of("no sub", caller(PEER, null, key, Set.of("busops"))),
        Arguments.of(
            "the sub in another letter case", caller("PEER-A", "PEER-A", key, Set.of("busops"))),
        Arguments.of(
            "another audience",
            caller(PEER, PEER, List.of("intent-definition-ms"), Set.of("busops"))),
        Arguments.of(
            "the key and another audience",
            caller(PEER, PEER, List.of(SERVICE_KEY, "other"), Set.of("busops"))),
        Arguments.of("no audience", caller(PEER, PEER, List.of(), Set.of("busops"))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unboundTokens")
  @DisplayName("Not bound: GROUP_NOT_AUTHORIZED, no roles, no grant source, no peer identity")
  void aPlatformEntryIsRefusedForATokenNotBoundToIt(
      String description, GroupRoleResolver.Caller caller) {
    for (GroupPolicy.UnconfiguredDefault unconfiguredDefault :
        GroupPolicy.UnconfiguredDefault.values()) {
      GroupRoleResolution resolution = resolver.resolve(platform(), caller, unconfiguredDefault);

      assertThat(resolution.denial()).as(description).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
      assertThat(resolution.derivedRoles()).as(description).isNull();
      assertThat(resolution.grantSource()).as(description).isNull();
      assertThat(resolution.peerIdentity()).as(description).isNull();
    }
  }

  @Test
  @DisplayName("Not bound: refused whatever roles the token holds, the binding before the roles")
  void anUnboundTokenIsRefusedWhateverRolesItHolds() {
    for (Set<String> tokenRoles :
        List.of(Set.<String>of(), Set.of("busops"), Set.of("devops"), Set.of("hubops"))) {
      GroupRoleResolution resolution =
          resolver.resolve(
              platform(),
              caller("other-svc", "other-svc", List.of(SERVICE_KEY), tokenRoles),
              GroupPolicy.UnconfiguredDefault.COARSE_ONLY);

      assertThat(resolution.denial())
          .as("token roles %s", tokenRoles)
          .isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
    }
  }

  @Test
  @DisplayName("The receiving service's key is the configured service audience")
  void theAudienceIsTheConfiguredServiceKey() {
    EntryGroupRoleResolver renamed =
        new EntryGroupRoleResolver(new ServiceJwtProperties("id-ms-blue"));

    assertThat(
            renamed
                .resolve(
                    platform(),
                    caller(PEER, PEER, List.of("id-ms-blue"), Set.of("busops")),
                    GroupPolicy.UnconfiguredDefault.COARSE_ONLY)
                .denial())
        .isNull();
    assertThat(
            renamed
                .resolve(
                    platform(),
                    bound(Set.of("busops")),
                    GroupPolicy.UnconfiguredDefault.COARSE_ONLY)
                .denial())
        .isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
  }

  // ---- the controls -----------------------------------------------------------------------------

  @Test
  @DisplayName("Platform entry: the controls, an ordinary entry and no entry still resolve")
  void anOrdinaryEntryAndNoEntryStillResolve() {
    GroupRoleResolver.Caller busops =
        caller("https://idp", "alice", List.of("intent-definition-ms"), Set.of("busops"));
    GroupRoleResolver.Caller devops =
        caller("https://idp", "alice", List.of("intent-definition-ms"), Set.of("devops"));
    GroupRoleResolution ordinary =
        resolver.resolve(
            Optional.of(ordinaryEntry()), busops, GroupPolicy.UnconfiguredDefault.COARSE_ONLY);
    GroupRoleResolution mismatch =
        resolver.resolve(
            Optional.of(ordinaryEntry()), devops, GroupPolicy.UnconfiguredDefault.COARSE_ONLY);
    GroupRoleResolution none =
        resolver.resolve(Optional.empty(), busops, GroupPolicy.UnconfiguredDefault.COARSE_ONLY);
    GroupRoleResolution denied =
        resolver.resolve(Optional.empty(), busops, GroupPolicy.UnconfiguredDefault.DENY);

    assertThat(ordinary.denial()).isNull();
    assertThat(ordinary.derivedRoles()).containsExactly("busops");
    assertThat(ordinary.grantSource()).isEqualTo("group");
    assertThat(ordinary.peerIdentity()).isNull();
    assertThat(mismatch.denial()).isEqualTo(GroupReason.GROUP_ROLE_MISMATCH);
    assertThat(none.denial()).isNull();
    assertThat(none.grantSource()).isEqualTo("coarse-only");
    assertThat(none.peerIdentity()).isNull();
    assertThat(denied.denial()).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
  }

  @Test
  @DisplayName("Ordinary entry: a service token with no roles claim holds the entry's roles")
  void anOrdinaryEntryGivesItsRolesToAServiceTokenWithNoRolesClaim() {
    GroupRoleResolution resolution =
        resolver.resolve(
            Optional.of(ordinaryEntry()),
            bound(Set.of()),
            GroupPolicy.UnconfiguredDefault.COARSE_ONLY);

    assertThat(resolution.denial()).isNull();
    assertThat(resolution.derivedRoles()).containsExactly("busops");
    assertThat(resolution.grantSource()).isEqualTo("group");
    assertThat(resolution.peerIdentity())
        .as("an ordinary entry binds no peer identity, whichever decoder verified the token")
        .isNull();
  }
}
