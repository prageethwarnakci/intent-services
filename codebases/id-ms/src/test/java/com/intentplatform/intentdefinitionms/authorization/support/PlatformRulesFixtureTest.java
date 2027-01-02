package com.intentplatform.intentdefinitionms.authorization.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PlatformRulesFixtureTest {

  @TempDir Path directory;

  @ParameterizedTest
  @ValueSource(strings = {"off", "observe", "enforce"})
  void theFileLoadsWithOnePlatformEntryAndTwoOrdinaryEntries(String mode) {
    GroupPolicy policy = GroupRulesLoader.load(PlatformRulesFixture.writeTo(directory, mode));

    assertThat(policy.mode().name()).isEqualToIgnoringCase(mode);
    GroupPolicy.Entry platform = policy.resolve(PlatformRulesFixture.PLATFORM_GROUP).orElseThrow();
    assertThat(platform.platform()).isTrue();
    assertThat(platform.peerIdentities()).containsExactly(PlatformRulesFixture.PLATFORM_PEER);
    assertThat(platform.roles()).containsExactly(GroupPolicy.Role.BUSOPS);
    assertThat(platform.specifications()).containsExactly("*");
    GroupPolicy.Entry ordinary = policy.resolve(PlatformRulesFixture.ORDINARY_GROUP).orElseThrow();
    assertThat(ordinary.platform()).isFalse();
    assertThat(ordinary.specifications()).containsExactly(PlatformRulesFixture.ORDINARY_KEY);
    assertThat(policy.resolve(PlatformRulesFixture.DEVOPS_GROUP).orElseThrow().roles())
        .containsExactly(GroupPolicy.Role.DEVOPS);
  }

  @ParameterizedTest
  @ValueSource(strings = {"off", "observe", "enforce"})
  void theNoEntriesFileLoadsWithNoEntry(String mode) {
    GroupPolicy policy =
        GroupRulesLoader.load(PlatformRulesFixture.writeNoEntriesTo(directory, mode));

    assertThat(policy.resolve(PlatformRulesFixture.PLATFORM_GROUP)).isEmpty();
    assertThat(policy.resolve(PlatformRulesFixture.ORDINARY_GROUP)).isEmpty();
  }
}
