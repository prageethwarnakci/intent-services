package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.sha256Hex;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * No hot reload (OpenSpec change {@code id-ms-group-authorization-phase-1-file-and-chart}, task
 * 2.5; spec "The policy is fixed for the life of the instance"; ADR-021 section 6.2 "Rollout": "Hot
 * reload of the mounted file is not used: start-up is the only place the file is parsed, so every
 * running pod holds one validated policy").
 *
 * <p>A running instance keeps its loaded policy and its reported hash when the mounted file changes
 * under it; only an instance started afterwards holds the new ones. The file is changed in place,
 * and also replaced atomically the way a ConfigMap volume update swaps its files.
 */
class GroupPolicyNoHotReloadTest {

  private static final String METRIC = "id_ms_group_authorization_policy_info";

  /** Long enough for a polling or scheduled reload to have fired several times. */
  private static final long GRACE_MILLIS = 1_500;

  private static final byte[] BEFORE =
      utf8(fileWithGroup("old-group", "roles: [busops]\nspecifications: [old-key]"));

  private static final byte[] AFTER =
      utf8(
          fileWithGroup("new-group", "roles: [devops]\nspecifications: [new-key]")
              .replace("mode: observe", "mode: enforce"));

  private static Double infoValue(MeterRegistry registry, String hash) {
    Gauge gauge = registry.find(METRIC).tag("hash", hash).gauge();
    return gauge == null ? null : gauge.value();
  }

  private static void change(Path file, byte[] content, String how) {
    try {
      if (how.equals("overwritten in place")) {
        Files.write(file, content);
      } else {
        Path replacement = Files.write(file.resolveSibling("rules.yaml.tmp"), content);
        Files.move(
            replacement, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void waitForAReloadToHaveHadItsChance() {
    try {
      TimeUnit.MILLISECONDS.sleep(GRACE_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @ParameterizedTest(name = "file {0}")
  @ValueSource(strings = {"overwritten in place", "replaced atomically"})
  @DisplayName("No hot reload: a running instance keeps its policy and hash when the file changes")
  void aRunningInstanceKeepsItsPolicyAndHashWhenTheFileChanges(String how, @TempDir Path directory)
      throws IOException {
    Path file = Files.write(directory.resolve("rules.yaml"), BEFORE);
    String hashBefore = sha256Hex(BEFORE);
    String hashAfter = sha256Hex(AFTER);

    runnerFor(file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              MeterRegistry registry = context.getBean(MeterRegistry.class);
              assertThat(policy.mode()).isEqualTo(Mode.OBSERVE);
              assertThat(policy.policyVersion()).isEqualTo(hashBefore);
              assertThat(infoValue(registry, hashBefore)).isEqualTo(1.0);

              change(file, AFTER, how);
              assertThat(Files.readAllBytes(file)).as("the mounted file changed").isEqualTo(AFTER);
              waitForAReloadToHaveHadItsChance();

              assertThat(context.getBean(GroupPolicy.class))
                  .as("the same policy object")
                  .isSameAs(policy);
              assertThat(policy.mode()).isEqualTo(Mode.OBSERVE);
              assertThat(policy.policyVersion()).isEqualTo(hashBefore);
              assertThat(policy.resolve("old-group")).isPresent();
              assertThat(policy.resolve("old-group").orElseThrow().specifications())
                  .containsExactly("old-key");
              assertThat(policy.resolve("new-group")).isEmpty();
              assertThat(infoValue(registry, hashBefore)).isEqualTo(1.0);
              assertThat(infoValue(registry, hashAfter)).isNull();
              assertThat(registry.find(METRIC).meters()).hasSize(1);
            });
  }

  @ParameterizedTest(name = "file {0}")
  @ValueSource(strings = {"overwritten in place", "replaced atomically"})
  @DisplayName("No hot reload: an instance started after the change holds the new policy and hash")
  void anInstanceStartedAfterTheChangeHoldsTheNewPolicyAndHash(String how, @TempDir Path directory)
      throws IOException {
    Path file = Files.write(directory.resolve("rules.yaml"), BEFORE);
    String hashBefore = sha256Hex(BEFORE);
    String hashAfter = sha256Hex(AFTER);

    runnerFor(file)
        .run(
            context ->
                assertThat(context.getBean(GroupPolicy.class).policyVersion())
                    .isEqualTo(hashBefore));
    change(file, AFTER, how);

    runnerFor(file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              MeterRegistry registry = context.getBean(MeterRegistry.class);
              assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
              assertThat(policy.policyVersion()).isEqualTo(hashAfter);
              assertThat(policy.resolve("new-group").orElseThrow().specifications())
                  .containsExactly("new-key");
              assertThat(policy.resolve("old-group")).isEmpty();
              assertThat(infoValue(registry, hashAfter)).isEqualTo(1.0);
              assertThat(infoValue(registry, hashBefore)).isNull();
            });
  }
}
