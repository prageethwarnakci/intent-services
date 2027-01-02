package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runnerWithEnvironment;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.write;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Entry;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Start-up tests for the one-name rule of a platform entry (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, task 2.3; spec "Wildcard and platform
 * entries are validated at start-up"; ADR-021 section 13.1 item 4; ID-AC-027). Production wiring
 * under test: {@link GroupAuthorizationConfiguration} with {@link GroupRulesLoader}.
 *
 * <p>A platform entry lists exactly one ServiceAccount name in {@code peerIdentities}, and the
 * start-up of the service neither reads nor needs a peer identity source: the setting is gone, so a
 * leftover value of it is ignored whatever its content. Every case runs in the default profile and
 * in {@code prod}, with an {@code ApplicationContextRunner} holding only the group rules wiring,
 * like {@link GroupAuthorizationStartupTest}. Profile {@code null} is the default profile.
 *
 * <p>The removed setting is spelled out here and not taken from {@link GroupAuthorizationContexts},
 * which no longer names it once it is gone.
 */
class GroupAuthorizationPlatformEntryStartupTest {

  private static final String GROUP = "platform-ic-ms";

  private static final String LEFTOVER_PROPERTY = "intent.authorization.group.peer-identity-source";
  private static final String LEFTOVER_VARIABLE = "INTENT_AUTHORIZATION_GROUP_PEER_IDENTITY_SOURCE";
  private static final String RULES_PATH_VARIABLE = "INTENT_AUTHORIZATION_GROUP_RULES_PATH";

  /** A complete file whose one group is a platform entry with the given {@code peerIdentities}. */
  private static String platformFile(String peerIdentities) {
    return fileWithGroup(GROUP, platformBody("peerIdentities: " + peerIdentities));
  }

  private static String platformBody(String peerIdentitiesLine) {
    return "platform: true\nroles: [devops]\nspecifications: ['*']\n" + peerIdentitiesLine;
  }

  private static InvalidGroupRulesException refusalIn(Throwable startupFailure) {
    return causeOfType(startupFailure, InvalidGroupRulesException.class)
        .orElseThrow(
            () ->
                new AssertionError(
                    "no InvalidGroupRulesException in the cause chain of " + startupFailure));
  }

  // ---- a platform entry that lists exactly one name starts -------------------------------------

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "prod"},
      nullValues = "null")
  @DisplayName(
      "Start-up: a platform entry listing one ServiceAccount name starts with no source setting")
  void aPlatformEntryListingOneNameStartsWithNoSourceSetting(
      String profile, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", platformFile("[ic-ms]"));

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              Entry entry = context.getBean(GroupPolicy.class).resolve(GROUP).orElseThrow();
              assertThat(entry.platform()).isTrue();
              assertThat(entry.peerIdentities()).containsExactly("ic-ms");
            });
  }

  // ---- a platform entry that lists more than one name stops start-up ---------------------------

  @ParameterizedTest(name = "profile {0}")
  @CsvSource(
      value = {"null", "prod"},
      nullValues = "null")
  @DisplayName(
      "Start-up: a platform entry listing more than one name stops start-up naming the group and"
          + " peerIdentities")
  void aPlatformEntryListingMoreThanOneNameStopsStartUp(String profile, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", platformFile("[ic-ms, another-service]"));

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              // The refusal names the group and the list of names, and must not blame a peer
              // identity source, a concept that no longer exists.
              assertThat(refusalIn(context.getStartupFailure()).getMessage())
                  .as("the refusal names the group and the list")
                  .contains(GROUP, "peerIdentities")
                  .as("the refusal is about the list of names, not about a peer identity source")
                  .doesNotContainIgnoringCase("peer identity source");
            });
  }

  // ---- a platform entry that lists no name stops start-up (unchanged by the removal) -----------

  static Stream<Arguments> platformEntriesListingNoName() {
    return Stream.of(null, "prod")
        .flatMap(
            profile ->
                Stream.of(
                    Arguments.of(profile, "no peerIdentities key", platformBody("")),
                    Arguments.of(
                        profile, "peerIdentities: []", platformBody("peerIdentities: []"))));
  }

  @ParameterizedTest(name = "profile {0}, {1}")
  @MethodSource("platformEntriesListingNoName")
  @DisplayName(
      "Start-up: a platform entry listing no name stops start-up naming the group and"
          + " peerIdentities")
  void aPlatformEntryListingNoNameStopsStartUp(
      String profile, String shape, String entryBody, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", fileWithGroup(GROUP, entryBody));

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(refusalIn(context.getStartupFailure()).getMessage())
                  .contains(GROUP, "peerIdentities");
            });
  }

  // ---- a leftover peer identity source setting is ignored --------------------------------------

  /** How a leftover value reaches the context: as the chart passed it, or as a property. */
  private enum Channel {
    PROPERTY,
    ENVIRONMENT_VARIABLE
  }

  /** The leftover values: the one the removed setting accepted besides none, and one it refused. */
  private static final String[] LEFTOVER_VALUES = {"forwarded-client-cert", "kerberos"};

  private static ApplicationContextRunner runnerWithLeftover(
      String profile, Channel channel, String value, Path rulesFile) {
    return switch (channel) {
      case PROPERTY ->
          runner(profile, RULES_PATH_PROPERTY + "=" + rulesFile, LEFTOVER_PROPERTY + "=" + value);
      case ENVIRONMENT_VARIABLE -> {
        ApplicationContextRunner runner =
            runnerWithEnvironment(
                Map.of(RULES_PATH_VARIABLE, rulesFile.toString(), LEFTOVER_VARIABLE, value));
        yield profile == null
            ? runner
            : runner.withInitializer(
                context -> context.getEnvironment().setActiveProfiles(profile));
      }
    };
  }

  static Stream<Arguments> leftoverSettings(String... values) {
    return Stream.of(null, "prod")
        .flatMap(
            profile ->
                Stream.of(Channel.values())
                    .flatMap(
                        channel ->
                            Stream.of(values).map(value -> Arguments.of(profile, channel, value))));
  }

  static Stream<Arguments> everyLeftoverSetting() {
    return leftoverSettings(LEFTOVER_VALUES);
  }

  static Stream<Arguments> theLeftoverSettingTheOldBuildRefusedAtStartUp() {
    return leftoverSettings("forwarded-client-cert");
  }

  @ParameterizedTest(name = "profile {0}, {1} = {2}")
  @MethodSource("everyLeftoverSetting")
  @DisplayName(
      "Start-up: a leftover peer identity source setting is ignored and a platform entry listing"
          + " one name starts")
  void aLeftoverPeerIdentitySourceSettingIsIgnored(
      String profile, Channel channel, String value, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", platformFile("[ic-ms]"));

    runnerWithLeftover(profile, channel, value, file)
        .run(
            context -> {
              assertThat(context)
                  .as("the leftover %s %s is not read", channel, value)
                  .hasNotFailed();
              Entry entry = context.getBean(GroupPolicy.class).resolve(GROUP).orElseThrow();
              assertThat(entry.peerIdentities()).containsExactly("ic-ms");
            });
  }

  @ParameterizedTest(name = "profile {0}, {1} = {2}")
  @MethodSource("theLeftoverSettingTheOldBuildRefusedAtStartUp")
  @DisplayName("Start-up: a leftover peer identity source setting does not relax the one-name rule")
  void aLeftoverPeerIdentitySourceSettingDoesNotRelaxTheOneNameRule(
      String profile, Channel channel, String value, @TempDir Path directory) {
    Path file = write(directory, "rules.yaml", platformFile("[ic-ms, another-service]"));

    runnerWithLeftover(profile, channel, value, file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(refusalIn(context.getStartupFailure()).getMessage())
                  .contains(GROUP, "peerIdentities");
            });
  }
}
