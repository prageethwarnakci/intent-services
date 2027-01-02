package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The production seam of the service decoder (OpenSpec change {@code kms-signed-service-jwt}, slice
 * S1, task 2.9): the listed service names are the {@code peerIdentities} of the loaded {@code
 * platform} entries, as {@link GroupPolicy#platformPeerIdentities()} gives them. The policies are
 * loaded through the public rules loader; each platform entry lists exactly one ServiceAccount
 * name, as the loader requires, so a set of several names comes from several platform entries. The
 * policy of an instance with no rules file is covered by {@code
 * ServiceIssuerNamesProductionWiringTest}, because the policy of an empty rules file is built where
 * this package cannot reach.
 */
class PolicyServiceIssuerNamesTest {

  private static final String HEADER = "mode: observe\nunconfiguredDefault: coarse-only\n";

  private static final String PLATFORM_ENTRIES =
      """
      groups:
        platform-one:
          platform: true
          roles: [devops]
          specifications: ['*']
          peerIdentities: [ic-ms]
        platform-two:
          platform: true
          roles: [devops]
          intents: ['*']
          peerIdentities: [ii-ms]
        platform-three:
          platform: true
          roles: [devops]
          intents: ['*']
          peerIdentities: [ia-ms]
      """;

  private static final String PLATFORM_AND_ORDINARY_ENTRIES =
      """
      groups:
        platform-one:
          platform: true
          roles: [devops]
          specifications: ['*']
          peerIdentities: [ic-ms]
        platform-two:
          platform: true
          roles: [devops]
          intents: ['*']
          peerIdentities: [ii-ms]
        platform-three:
          platform: true
          roles: [devops]
          intents: ['*']
          peerIdentities: [ia-ms]
        tenant-group:
          roles: [busops]
          specifications: [shared-slice]
          peerIdentities: [not-a-platform-peer]
      """;

  private static final String ORDINARY_ENTRY_ONLY =
      """
      groups:
        tenant-group:
          roles: [busops]
          specifications: [shared-slice]
          peerIdentities: [not-a-platform-peer]
      """;

  private static GroupPolicy policy(String groups) {
    return GroupRulesLoader.load((HEADER + groups).getBytes(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("Service issuer names: a policy with no entries lists no name")
  void aPolicyWithNoEntriesListsNoName() {
    assertThat(new PolicyServiceIssuerNames(policy("")).names()).isEmpty();
  }

  @Test
  @DisplayName("Service issuer names: the names are the peer identities of the platform entries")
  void theNamesArePeerIdentitiesOfThePlatformEntries() {
    GroupPolicy policy = policy(PLATFORM_ENTRIES);

    assertThat(new PolicyServiceIssuerNames(policy).names())
        .containsExactlyInAnyOrder("ic-ms", "ii-ms", "ia-ms")
        .isEqualTo(policy.platformPeerIdentities());
  }

  @Test
  @DisplayName("Service issuer names: the peer identities of an ordinary entry are not names")
  void thePeerIdentitiesOfAnOrdinaryEntryAreNotNames() {
    assertThat(new PolicyServiceIssuerNames(policy(PLATFORM_AND_ORDINARY_ENTRIES)).names())
        .containsExactlyInAnyOrder("ic-ms", "ii-ms", "ia-ms")
        .doesNotContain("not-a-platform-peer");

    assertThat(new PolicyServiceIssuerNames(policy(ORDINARY_ENTRY_ONLY)).names()).isEmpty();
  }

  @Test
  @DisplayName("Service issuer names: the set cannot be changed by the caller")
  void theSetCannotBeChangedByTheCaller() {
    var names = new PolicyServiceIssuerNames(policy(PLATFORM_ENTRIES)).names();

    assertThatThrownBy(() -> names.add("intruder-ms"))
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> names.remove("ic-ms"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
