package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.fileWithQuotedGroup;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.load;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.write;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The group id lower-casing is ASCII only, for the lookup and the rules file (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, task 2.20, answer 12 and option A; task 3.13:
 * {@link GroupIdSyntax} is the one definition that the filter, the lookup, the audit record and the
 * rules loader share).
 *
 * <p>The policy lookup lower-cases a received value, so a received value holding the Kelvin sign
 * (U+212A, which {@code String.toLowerCase} folds into {@code k}) must not resolve the entry whose
 * id has a {@code k}. A group id in the rules file that holds a non-ASCII character is refused at
 * start-up exactly like an upper-case id; that already holds, because the loader refuses an id that
 * is not its own lower-case form, and the cases here keep it so once the definition changes.
 *
 * <p>Every non-ASCII character in this file is a unicode escape.
 */
class GroupIdAsciiOnlyLookupAndRulesTest {

  private static final String KELVIN = "\u212A";

  // ---- the lookup ------------------------------------------------------------------------------

  @ParameterizedTest(name = "received [{0}]")
  @ValueSource(strings = {"gk1", "GK1", "gK1"})
  @DisplayName("Lookup: an ASCII received value resolves the lower-case entry, whatever its case")
  void anAsciiReceivedValueResolvesTheEntry(String received) {
    GroupPolicy policy = load(fileWithQuotedGroup("gk1", "roles: [busops]"));

    assertThat(policy.resolve(received)).isPresent();
    assertThat(policy.resolve(received).orElseThrow().groupId()).isEqualTo("gk1");
  }

  static Stream<Arguments> lookAlikes() {
    return Stream.of(
        Arguments.of("the Kelvin sign for k", "g" + KELVIN + "1"),
        Arguments.of("the Kelvin sign first", KELVIN + "ab"),
        Arguments.of("the Kelvin sign with upper-case ASCII", "G" + KELVIN + "1"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("lookAlikes")
  @DisplayName(
      "Lookup: a received value that only lower-casing would fold into an entry id is not it")
  void aLookAlikeResolvesNothing(String name, String received) {
    GroupPolicy policy =
        load(fileWithQuotedGroup("gk1", "roles: [busops]") + "  kab:\n    roles: [devops]\n");

    assertThat(policy.resolve("gk1")).as("the control: the ASCII form resolves").isPresent();
    assertThat(policy.resolve("kab")).as("the control: the ASCII form resolves").isPresent();
    assertThat(policy.resolve(received)).isEmpty();
  }

  // ---- the rules file --------------------------------------------------------------------------

  static Stream<Arguments> groupIdsTheFileRefuses() {
    return Stream.of(
        Arguments.of("an upper-case id", "GK1"),
        Arguments.of("the Kelvin sign inside an id", "g" + KELVIN + "1"),
        Arguments.of("the Kelvin sign first", KELVIN + "ab"),
        Arguments.of("an upper-case id with the Kelvin sign", "G" + KELVIN + "1"),
        Arguments.of("a dotted capital I", "\u0130ab"),
        Arguments.of("a fullwidth letter", "g\uFF411"),
        Arguments.of("another non-ASCII character", "gr\u00FCp"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("groupIdsTheFileRefuses")
  @DisplayName("Rules file: a group id with an upper-case or non-ASCII character is refused")
  void aGroupIdTheSyntaxRefusesIsRefused(String name, String groupId) {
    assertThatThrownBy(() -> load(fileWithQuotedGroup(groupId, "roles: [busops]")))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("is not valid");
  }

  @Test
  @DisplayName("Rules file: a lower-case ASCII id holding a k is accepted")
  void aLowerCaseAsciiIdHoldingAKIsAccepted() {
    GroupPolicy policy = load(fileWithQuotedGroup("gk1", "roles: [busops]"));

    assertThat(policy.resolve("gk1")).isPresent();
  }

  // ---- start-up --------------------------------------------------------------------------------

  @ParameterizedTest(name = "profile {0}")
  @NullSource
  @ValueSource(strings = "prod")
  @DisplayName("Start-up: a rules file with the Kelvin sign in a group id stops the context")
  void aKelvinSignInTheFileStopsStartUp(String profile, @TempDir Path directory) {
    Path file =
        write(directory, "rules.yaml", fileWithQuotedGroup("g" + KELVIN + "1", "roles: [busops]"));

    runner(profile, RULES_PATH_PROPERTY + "=" + file)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class))
                  .as("an invalid rules file, not another failure")
                  .isPresent();
            });
  }

  @Test
  @DisplayName("Start-up: the same file with a lower-case ASCII id starts the context")
  void aLowerCaseAsciiIdStartsTheContext(@TempDir Path directory) {
    Path file = write(directory, "rules.yaml", fileWithQuotedGroup("gk1", "roles: [busops]"));

    runner(null, RULES_PATH_PROPERTY + "=" + file)
        .run(context -> assertThat(context).hasNotFailed());
  }
}
