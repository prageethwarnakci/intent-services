package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The role resolver given a {@code platform} entry (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 4; ADR-021 11.1
 * step 3 and section 12). A platform entry's roles depend on the service token binding, which this
 * resolver does not check yet. The rules loader accepts a platform entry that lists exactly one
 * name, so the resolver must fail closed: it throws, and the filter turns that into the governed
 * {@code 500} under {@code enforce} (see the functional tests of the platform entry).
 */
class EntryGroupRoleResolverPlatformEntryTest {

  private final EntryGroupRoleResolver resolver = new EntryGroupRoleResolver();

  private static GroupPolicy.Entry ordinaryEntry() {
    return new GroupPolicy.Entry(
        "g1",
        Set.of(GroupPolicy.Role.BUSOPS),
        List.of("shared-slice"),
        List.of(),
        false,
        List.of());
  }

  @ParameterizedTest(name = "a platform entry with the unconfigured default {0} throws")
  @EnumSource(GroupPolicy.UnconfiguredDefault.class)
  @DisplayName("Platform entry: the resolver throws instead of granting the entry's roles")
  void aPlatformEntryThrowsInsteadOfGrantingItsRoles(
      GroupPolicy.UnconfiguredDefault unconfiguredDefault) {
    Optional<GroupPolicy.Entry> entry = Optional.of(GroupPlatformEntryLookup.platformEntry());

    assertThatThrownBy(() -> resolver.resolve(entry, Set.of("busops"), unconfiguredDefault))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageNotContaining(GroupPlatformEntryLookup.PLATFORM_GROUP)
        .hasMessageNotContaining("busops");
  }

  @Test
  @DisplayName("Platform entry: it throws whatever roles the token holds")
  void itThrowsWhateverRolesTheTokenHolds() {
    Optional<GroupPolicy.Entry> entry = Optional.of(GroupPlatformEntryLookup.platformEntry());

    for (Set<String> tokenRoles : List.of(Set.<String>of(), Set.of("busops"), Set.of("hubops"))) {
      assertThatThrownBy(
              () ->
                  resolver.resolve(entry, tokenRoles, GroupPolicy.UnconfiguredDefault.COARSE_ONLY))
          .as("token roles %s", tokenRoles)
          .isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  @DisplayName("Platform entry: the controls, an ordinary entry and no entry still resolve")
  void anOrdinaryEntryAndNoEntryStillResolve() {
    GroupRoleResolution ordinary =
        resolver.resolve(
            Optional.of(ordinaryEntry()),
            Set.of("busops"),
            GroupPolicy.UnconfiguredDefault.COARSE_ONLY);
    GroupRoleResolution mismatch =
        resolver.resolve(
            Optional.of(ordinaryEntry()),
            Set.of("devops"),
            GroupPolicy.UnconfiguredDefault.COARSE_ONLY);
    GroupRoleResolution none =
        resolver.resolve(
            Optional.empty(), Set.of("busops"), GroupPolicy.UnconfiguredDefault.COARSE_ONLY);
    GroupRoleResolution denied =
        resolver.resolve(Optional.empty(), Set.of("busops"), GroupPolicy.UnconfiguredDefault.DENY);

    assertThat(ordinary.denial()).isNull();
    assertThat(ordinary.derivedRoles()).containsExactly("busops");
    assertThat(ordinary.grantSource()).isEqualTo("group");
    assertThat(mismatch.denial()).isEqualTo(GroupReason.GROUP_ROLE_MISMATCH);
    assertThat(none.denial()).isNull();
    assertThat(none.grantSource()).isEqualTo("coarse-only");
    assertThat(denied.denial()).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
  }
}
