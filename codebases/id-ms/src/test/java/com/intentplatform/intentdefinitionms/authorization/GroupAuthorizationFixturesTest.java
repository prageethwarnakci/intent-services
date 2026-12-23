package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.causeOfType;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.sha256Hex;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.ROLLBACK_REMOVED_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.createBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Entry;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Role;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Tests of the group test fixtures (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.18; capability {@code
 * id-ms-group-authorization-status}, requirement "ID MS provides group test fixtures"). Each
 * fixture must build what its name says, so that the tests of the filter, the binding and the audit
 * can use it without copying a rules file.
 *
 * <p>What a fixture does to a request (the {@code 403 GROUP_NOT_AUTHORIZED} for an unbound create,
 * the audit policy version after a rollback) needs the group-context filter and the binding, which
 * the next test batches add; those cases use these fixtures there.
 */
class GroupAuthorizationFixturesTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  // ---- a valid rules file in each mode ---------------------------------------------------------

  @ParameterizedTest(name = "mode {0}")
  @EnumSource(
      value = Fixture.class,
      names = {"OFF", "OBSERVE", "ENFORCE"})
  @DisplayName("Fixture: each mode starts the service with a valid file and the status reports it")
  void eachModeStartsTheServiceAndTheStatusReportsIt(Fixture fixture, @TempDir Path directory) {
    runnerFor(fixture.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              assertThat(policy.mode()).isEqualTo(Mode.valueOf(fixture.name()));

              GroupAuthorizationStatus status = context.getBean(GroupAuthorizationStatus.class);
              assertThat(status.rulesLoaded()).isTrue();
              assertThat(status.mode()).isEqualTo(Mode.valueOf(fixture.name()));
              assertThat(status.policyVersion()).isEqualTo(fixture.sha256());
            });
  }

  @Test
  @DisplayName("Fixture: the three mode files differ in the mode and so in their hash")
  void theThreeModeFilesDifferInTheirHash() {
    assertThat(Fixture.OFF.sha256())
        .isNotEqualTo(Fixture.OBSERVE.sha256())
        .isNotEqualTo(Fixture.ENFORCE.sha256());
    assertThat(Fixture.OBSERVE.sha256()).isNotEqualTo(Fixture.ENFORCE.sha256());
  }

  @Test
  @DisplayName("Fixture: the hash is the sha256 of the file bytes and the file is written as is")
  void theHashIsTheSha256OfTheBytesAndTheFileIsWrittenAsIs(@TempDir Path directory)
      throws Exception {
    for (Fixture fixture : Fixture.values()) {
      Path written = fixture.writeTo(directory);

      assertThat(Files.readAllBytes(written)).isEqualTo(fixture.bytes());
      assertThat(fixture.sha256()).isEqualTo(sha256Hex(fixture.bytes()));
      assertThat(written.getFileName().toString()).isEqualTo(fixture.fileName());
    }
  }

  // ---- two groups bound to different keys ------------------------------------------------------

  @ParameterizedTest(name = "mode {0}")
  @EnumSource(
      value = Fixture.class,
      names = {"OFF", "OBSERVE", "ENFORCE"})
  @DisplayName("Fixture: two groups are bound to different keys and no group reaches the other's")
  void twoGroupsAreBoundToDifferentKeys(Fixture fixture, @TempDir Path directory) {
    runnerFor(fixture.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);

              Entry one = policy.resolve(GROUP_ONE).orElseThrow();
              Entry two = policy.resolve(GROUP_TWO).orElseThrow();
              assertThat(one.roles()).isEqualTo(Set.of(Role.BUSOPS));
              assertThat(one.specifications()).containsExactly(KEY_OF_GROUP_ONE);
              assertThat(one.platform()).isFalse();
              assertThat(two.roles()).isEqualTo(Set.of(Role.DEVOPS));
              assertThat(two.specifications()).containsExactly(KEY_OF_GROUP_TWO);
              assertThat(two.platform()).isFalse();

              assertThat(one.specifications()).doesNotContain(KEY_OF_GROUP_TWO);
              assertThat(two.specifications()).doesNotContain(KEY_OF_GROUP_ONE);
              assertThat(policy.resolve("g3")).isEmpty();
            });
  }

  // ---- a create for a key the group is not bound to --------------------------------------------

  @Test
  @DisplayName("Fixture: the unbound key is in no group's list, the bound keys are in theirs")
  void theUnboundKeyIsInNoGroupsList(@TempDir Path directory) {
    runnerFor(Fixture.ENFORCE.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);

              assertThat(policy.resolve(GROUP_ONE).orElseThrow().specifications())
                  .contains(KEY_OF_GROUP_ONE)
                  .doesNotContain(UNBOUND_KEY);
              assertThat(policy.resolve(GROUP_TWO).orElseThrow().specifications())
                  .contains(KEY_OF_GROUP_TWO)
                  .doesNotContain(UNBOUND_KEY);
            });
  }

  @Test
  @DisplayName("Fixture: the create body names the given key and is otherwise a valid draft")
  void theCreateBodyNamesTheGivenKey() throws Exception {
    JsonNode unbound = JSON.readTree(createBody(UNBOUND_KEY));
    JsonNode bound = JSON.readTree(createBody(KEY_OF_GROUP_ONE));

    assertThat(unbound.path("specKey").asText()).isEqualTo(UNBOUND_KEY);
    assertThat(bound.path("specKey").asText()).isEqualTo(KEY_OF_GROUP_ONE);
    assertThat(unbound.path("name").asText()).isNotBlank();
    assertThat(bound.path("name").asText()).isEqualTo(unbound.path("name").asText());
  }

  // ---- a wildcard in an ordinary group ---------------------------------------------------------

  @Test
  @DisplayName("Fixture: a wildcard in an entry that is not a platform entry stops start-up")
  void aWildcardInAnOrdinaryGroupStopsStartUp(@TempDir Path directory) {
    runnerFor(Fixture.WILDCARD_IN_ORDINARY_GROUP.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasFailed();
              InvalidGroupRulesException refusal =
                  causeOfType(context.getStartupFailure(), InvalidGroupRulesException.class)
                      .orElseThrow(
                          () ->
                              new AssertionError(
                                  "no InvalidGroupRulesException in the cause chain of "
                                      + context.getStartupFailure()));
              assertThat(refusal).hasMessageContaining("'*'").hasMessageContaining(GROUP_ONE);
            });
  }

  @Test
  @DisplayName("Fixture: only the wildcard file holds a wildcard")
  void onlyTheWildcardFileHoldsAWildcard() {
    assertThat(text(Fixture.WILDCARD_IN_ORDINARY_GROUP)).contains("'*'");
    for (Fixture fixture :
        new Fixture[] {
          Fixture.OFF,
          Fixture.OBSERVE,
          Fixture.ENFORCE,
          Fixture.ROLLBACK_EARLIER,
          Fixture.ROLLBACK_LATER
        }) {
      assertThat(text(fixture)).as("%s must hold no wildcard", fixture).doesNotContain("*");
    }
  }

  // ---- a rollback ------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "Fixture: the later file removes a key and the earlier file, applied after it, restores")
  void anEarlierFileAppliedAfterALaterOneRestoresTheEarlierReach(@TempDir Path directory) {
    // Policy is fixed per instance, so a rollback is a later instance started on the earlier file.
    runnerFor(Fixture.ROLLBACK_LATER.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              Entry later = context.getBean(GroupPolicy.class).resolve(GROUP_ONE).orElseThrow();
              assertThat(later.specifications())
                  .contains(KEY_OF_GROUP_ONE)
                  .doesNotContain(ROLLBACK_REMOVED_KEY);
              assertThat(context.getBean(GroupAuthorizationStatus.class).policyVersion())
                  .isEqualTo(Fixture.ROLLBACK_LATER.sha256());
            });

    runnerFor(Fixture.ROLLBACK_EARLIER.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              Entry earlier = context.getBean(GroupPolicy.class).resolve(GROUP_ONE).orElseThrow();
              assertThat(earlier.specifications()).contains(KEY_OF_GROUP_ONE, ROLLBACK_REMOVED_KEY);
              assertThat(context.getBean(GroupAuthorizationStatus.class).policyVersion())
                  .isEqualTo(Fixture.ROLLBACK_EARLIER.sha256());
            });
  }

  @Test
  @DisplayName("Fixture: the two rollback files have different hashes and the same mode")
  void theTwoRollbackFilesHaveDifferentHashes() {
    assertThat(Fixture.ROLLBACK_EARLIER.sha256()).isNotEqualTo(Fixture.ROLLBACK_LATER.sha256());
    assertThat(text(Fixture.ROLLBACK_EARLIER)).contains("mode: enforce");
    assertThat(text(Fixture.ROLLBACK_LATER)).contains("mode: enforce");
  }

  private static String text(Fixture fixture) {
    return new String(fixture.bytes(), StandardCharsets.UTF_8);
  }
}
