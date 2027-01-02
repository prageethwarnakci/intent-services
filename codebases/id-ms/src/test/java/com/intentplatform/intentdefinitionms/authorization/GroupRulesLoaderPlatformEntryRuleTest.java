package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.load;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Entry;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Role;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Rules loader tests for the one-name rule of a platform entry (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, task 2.3; ADR-021 section 13.1 item 4; ID
 * MS specification 3.15; ID-AC-027). Production type under test: {@link GroupRulesLoader}.
 *
 * <p>A platform entry names the calling service by exactly one ServiceAccount name in {@code
 * peerIdentities}. An entry that lists none (missing key, empty list) is covered by {@code
 * GroupRulesLoaderTest}; this class covers the one-name rule itself: one name loads, more than one
 * is refused, and the refusal names the group and {@code peerIdentities} and nothing more of the
 * loader's wording.
 *
 * <p>The loader reads no peer identity source: a platform entry loads or is refused on its list
 * alone.
 */
class GroupRulesLoaderPlatformEntryRuleTest {

  private static final String GROUP = "platform-ic-ms";

  /** A complete file whose one group is a platform entry with the given {@code peerIdentities}. */
  private static String platformEntry(String peerIdentities) {
    return fileWithGroup(
        GROUP,
        "platform: true\nroles: [devops]\nspecifications: ['*']\npeerIdentities: "
            + peerIdentities);
  }

  /** A flow sequence of {@code count} distinct names: {@code [k0, k1, ...]}. */
  private static String distinctNames(int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> "k" + i)
        .collect(Collectors.joining(", ", "[", "]"));
  }

  private static void assertRefusedNamingTheGroupAndPeerIdentities(String peerIdentities) {
    assertThatThrownBy(() -> load(platformEntry(peerIdentities)))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining(GROUP)
        .hasMessageContaining("peerIdentities");
  }

  // ---- exactly one name loads ------------------------------------------------------------------

  @Test
  @DisplayName(
      "Rules file: a platform entry listing exactly one ServiceAccount name loads and holds it")
  void aPlatformEntryListingExactlyOneNameLoadsAndHoldsIt() {
    GroupPolicy policy = load(platformEntry("[ic-ms]"));

    Entry entry = policy.resolve(GROUP).orElseThrow();
    assertThat(entry.platform()).isTrue();
    assertThat(entry.roles()).containsExactly(Role.DEVOPS);
    assertThat(entry.specifications()).containsExactly("*");
    assertThat(entry.peerIdentities()).containsExactly("ic-ms");
  }

  // ---- more than one name is refused -----------------------------------------------------------

  @Test
  @DisplayName(
      "Rules file: a platform entry listing two names is refused naming the group and"
          + " peerIdentities")
  void aPlatformEntryListingTwoNamesIsRefused() {
    assertRefusedNamingTheGroupAndPeerIdentities("[ic-ms, another-service]");
  }

  @Test
  @DisplayName(
      "Rules file: a platform entry listing 1000 distinct names is refused naming the group and"
          + " peerIdentities")
  void aPlatformEntryListingOneThousandDistinctNamesIsRefused() {
    // 1000 is the most any list may hold (GroupRulesLoader.MAX_KEYS_PER_LIST), so only the
    // one-name rule can refuse this entry.
    assertRefusedNamingTheGroupAndPeerIdentities(distinctNames(GroupRulesLoader.MAX_KEYS_PER_LIST));
  }
}
