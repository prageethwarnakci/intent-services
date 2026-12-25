package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.ADR_SAMPLE;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.load;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Entry;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Role;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.UnconfiguredDefault;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The peer identities of the platform entries (OpenSpec change {@code kms-signed-service-jwt},
 * slice S1, task 2.9): {@link GroupPolicy#platformPeerIdentities()} holds the {@code
 * peerIdentities} of every entry whose {@code platform} flag is set, and nothing from any other
 * entry. These are the service names that the service decoder lists. Most policies here are built
 * from entries directly, each platform entry holding exactly one ServiceAccount name as the loader
 * requires; one test loads a rules file through the public loader.
 */
class GroupPolicyPlatformPeerIdentitiesTest {

  private static Entry platformEntry(String groupId, String... peerIdentities) {
    return new Entry(
        groupId, Set.of(Role.DEVOPS), List.of("*"), List.of(), true, List.of(peerIdentities));
  }

  private static Entry ordinaryEntry(String groupId, String... peerIdentities) {
    return new Entry(
        groupId,
        Set.of(Role.BUSOPS),
        List.of("shared-slice"),
        List.of(),
        false,
        List.of(peerIdentities));
  }

  private static GroupPolicy policyOf(Entry... entries) {
    Map<String, Entry> byGroupId = new LinkedHashMap<>();
    for (Entry entry : entries) {
      byGroupId.put(entry.groupId(), entry);
    }
    return new GroupPolicy(
        Mode.OBSERVE, UnconfiguredDefault.COARSE_ONLY, "0".repeat(64), byGroupId);
  }

  @Test
  @DisplayName("Platform peer identities: every platform entry contributes its peerIdentities")
  void everyPlatformEntryContributesItsPeerIdentities() {
    GroupPolicy policy =
        policyOf(
            platformEntry("platform-one", "ic-ms"),
            platformEntry("platform-two", "ii-ms"),
            platformEntry("platform-three", "ia-ms"));

    assertThat(policy.platformPeerIdentities())
        .containsExactlyInAnyOrder("ic-ms", "ii-ms", "ia-ms");
  }

  @Test
  @DisplayName("Platform peer identities: an ordinary entry contributes nothing")
  void anOrdinaryEntryContributesNothing() {
    GroupPolicy withPlatformEntry =
        policyOf(
            platformEntry("platform-one", "ic-ms"),
            ordinaryEntry("tenant-group", "not-a-platform-peer"));
    GroupPolicy ordinaryEntriesOnly =
        policyOf(
            ordinaryEntry("tenant-group", "not-a-platform-peer"),
            ordinaryEntry("another-group", "another-peer"));

    assertThat(withPlatformEntry.platformPeerIdentities()).containsExactly("ic-ms");
    assertThat(ordinaryEntriesOnly.platformPeerIdentities()).isEmpty();
  }

  @Test
  @DisplayName("Platform peer identities: a policy with no entries gives an empty set")
  void aPolicyWithNoEntriesGivesAnEmptySet() {
    assertThat(policyOf().platformPeerIdentities()).isEmpty();
  }

  @Test
  @DisplayName("Platform peer identities: an instance with no rules file gives an empty set")
  void aPolicyWithoutARulesFileGivesAnEmptySet() {
    assertThat(GroupRulesLoader.withoutRulesFile().platformPeerIdentities()).isEmpty();
  }

  @Test
  @DisplayName(
      "Platform peer identities: a loaded rules file gives the names of its platform entry")
  void aLoadedRulesFileGivesTheNamesOfItsPlatformEntry() {
    GroupPolicy policy = load(ADR_SAMPLE);

    assertThat(policy.platformPeerIdentities()).containsExactly("ic-ms");
  }

  @Test
  @DisplayName("Platform peer identities: the set cannot be changed, empty or not")
  void theSetCannotBeChanged() {
    Set<String> names = policyOf(platformEntry("platform-one", "ic-ms")).platformPeerIdentities();
    Set<String> noNames = policyOf().platformPeerIdentities();

    assertThatThrownBy(() -> names.add("intruder-ms"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> names.remove("ic-ms"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(names::clear).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> noNames.add("intruder-ms"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
