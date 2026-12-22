package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.RULES_PATH_PROPERTY;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runnerFor;
import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.sha256Hex;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Tests of the group-authorisation status (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.17, capability {@code
 * id-ms-group-authorization-status}). The status is an in-process holder, not an HTTP route: other
 * start-up checks read it, and it reports whether the group-context filter is registered, whether
 * the rules file was read and validated, the mode and the policy version.
 *
 * <p>The group-context filter is built in the next test batch, so here the registration is marked
 * by a stand-in bean that plays the part of the security chain: it asks for the status and marks
 * it. The case that needs the real filter in the real application is deferred to that batch.
 *
 * <p>The tests run on the small application context of {@link GroupAuthorizationContexts}, which
 * imports {@link GroupAuthorizationConfiguration}; the status bean must come from that wiring.
 */
class GroupAuthorizationStatusTest {

  private static final String MISSING_GROUP_AUTHORIZATION_MESSAGE =
      "(?is).*group\\s+authori[sz]ation.*";

  /** A bean that plays the part of the security chain registering the group-context filter. */
  record FilterStandIn() {}

  @TestConfiguration(proxyBeanMethods = false)
  static class FilterRegisteredStandIn {

    @Bean
    FilterStandIn filterStandIn(GroupAuthorizationStatus status) {
      status.markFilterRegistered();
      return new FilterStandIn();
    }
  }

  /** What another start-up check sees at the moment it first reads the status. */
  record FirstRead(boolean rulesLoaded, Mode mode, String policyVersion) {}

  @TestConfiguration(proxyBeanMethods = false)
  static class FirstReader {

    @Bean
    FirstRead firstRead(GroupAuthorizationStatus status) {
      return new FirstRead(status.rulesLoaded(), status.mode(), status.policyVersion());
    }
  }

  /** A start-up check that requires group authorisation, after the chain has registered. */
  record GuardPassed() {}

  @TestConfiguration(proxyBeanMethods = false)
  static class RequiringGuard {

    @Bean
    GuardPassed requiringGuard(
        GroupAuthorizationStatus status, ObjectProvider<FilterStandIn> chainFilter) {
      // Asking for the stand-in first is how a guard that follows the chain is ordered after it.
      chainFilter.getIfAvailable();
      status.requireGroupAuthorization();
      return new GuardPassed();
    }
  }

  // ---- the status in each mode -----------------------------------------------------------------

  @ParameterizedTest(name = "mode {0}")
  @EnumSource(
      value = Fixture.class,
      names = {"OFF", "OBSERVE", "ENFORCE"})
  @DisplayName("Status: with a valid rules file it reports registered, loaded, the mode and hash")
  void reportsRegisteredLoadedModeAndHashInEachMode(Fixture fixture, @TempDir Path directory) {
    Path file = fixture.writeTo(directory);

    runnerFor(file)
        .withUserConfiguration(FilterRegisteredStandIn.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupAuthorizationStatus status = context.getBean(GroupAuthorizationStatus.class);
              assertThat(status.filterRegistered()).isTrue();
              assertThat(status.rulesLoaded()).isTrue();
              assertThat(status.mode()).isEqualTo(Mode.valueOf(fixture.name()));
              assertThat(status.policyVersion()).isEqualTo(fixture.sha256());
              GroupPolicy policy = context.getBean(GroupPolicy.class);
              assertThat(status.mode()).isEqualTo(policy.mode());
              assertThat(status.policyVersion()).isEqualTo(policy.policyVersion());
            });
  }

  @Test
  @DisplayName("Status: the filter is reported not registered until something marks it")
  void theFilterIsNotRegisteredUntilMarked(@TempDir Path directory) {
    Path file = Fixture.OBSERVE.writeTo(directory);

    runnerFor(file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupAuthorizationStatus status = context.getBean(GroupAuthorizationStatus.class);
              assertThat(status.filterRegistered()).isFalse();
              assertThat(status.rulesLoaded()).isTrue();

              status.markFilterRegistered();

              assertThat(status.filterRegistered()).isTrue();
              // Marking again changes nothing and the rest of the status is as it was.
              status.markFilterRegistered();
              assertThat(status.filterRegistered()).isTrue();
              assertThat(status.rulesLoaded()).isTrue();
              assertThat(status.mode()).isEqualTo(Mode.OBSERVE);
              assertThat(status.policyVersion()).isEqualTo(Fixture.OBSERVE.sha256());
            });
  }

  // ---- no rules path ---------------------------------------------------------------------------

  @Test
  @DisplayName("Status: with no rules path the rules are not loaded and the mode is off")
  void withNoRulesPathTheRulesAreNotLoaded() {
    runner(null)
        .withUserConfiguration(FilterRegisteredStandIn.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupAuthorizationStatus status = context.getBean(GroupAuthorizationStatus.class);
              assertThat(status.filterRegistered()).isTrue();
              assertThat(status.rulesLoaded()).isFalse();
              assertThat(status.mode()).isEqualTo(Mode.OFF);
              assertThat(status.policyVersion()).isEqualTo(sha256Hex(new byte[0]));
            });
  }

  @ParameterizedTest(name = "path [{0}]")
  @ValueSource(strings = {"", "   "})
  @DisplayName("Status: a blank rules path is no rules path, so the rules are not loaded")
  void aBlankRulesPathIsNoRulesPath(String blank) {
    runner(null, RULES_PATH_PROPERTY + "=" + blank)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              GroupAuthorizationStatus status = context.getBean(GroupAuthorizationStatus.class);
              assertThat(status.rulesLoaded()).isFalse();
              assertThat(status.mode()).isEqualTo(Mode.OFF);
            });
  }

  @Test
  @DisplayName("Status: a rules file that is set and loaded is never reported as not loaded")
  void aLoadedFileIsNeverReportedAsNotLoaded(@TempDir Path directory) {
    // The negative of the case above: the same wiring, with a path, reports the rules loaded.
    runnerFor(Fixture.OFF.writeTo(directory))
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(GroupAuthorizationStatus.class).rulesLoaded()).isTrue();
            });
  }

  // ---- the status is filled before another start-up check reads it ------------------------------

  @ParameterizedTest(name = "mode {0}")
  @EnumSource(
      value = Fixture.class,
      names = {"OFF", "OBSERVE", "ENFORCE"})
  @DisplayName("Status: it is already filled when another start-up check first reads it")
  void itIsFilledWhenAnotherStartUpCheckFirstReadsIt(Fixture fixture, @TempDir Path directory) {
    runnerFor(fixture.writeTo(directory))
        .withUserConfiguration(FirstReader.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              FirstRead firstRead = context.getBean(FirstRead.class);
              assertThat(firstRead.rulesLoaded()).isTrue();
              assertThat(firstRead.mode()).isEqualTo(Mode.valueOf(fixture.name()));
              assertThat(firstRead.policyVersion()).isEqualTo(fixture.sha256());
            });
  }

  @Test
  @DisplayName("Status: with no rules path it is also filled when another check first reads it")
  void withNoRulesPathItIsFilledWhenAnotherCheckFirstReadsIt() {
    runner(null)
        .withUserConfiguration(FirstReader.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              FirstRead firstRead = context.getBean(FirstRead.class);
              assertThat(firstRead.rulesLoaded()).isFalse();
              assertThat(firstRead.mode()).isEqualTo(Mode.OFF);
              assertThat(firstRead.policyVersion()).isEqualTo(sha256Hex(new byte[0]));
            });
  }

  // ---- a guard that requires group authorisation -----------------------------------------------

  @ParameterizedTest(name = "mode {0}")
  @EnumSource(
      value = Fixture.class,
      names = {"OFF", "OBSERVE", "ENFORCE"})
  @DisplayName("Guard: it passes when the filter is registered and the rules are loaded, any mode")
  void theGuardPassesWhenRegisteredAndLoaded(Fixture fixture, @TempDir Path directory) {
    runnerFor(fixture.writeTo(directory))
        .withUserConfiguration(FilterRegisteredStandIn.class, RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(GuardPassed.class);
            });
  }

  @Test
  @DisplayName("Guard: it fails, naming group authorisation, when the filter is not registered")
  void theGuardFailsWhenTheFilterIsNotRegistered(@TempDir Path directory) {
    runnerFor(Fixture.ENFORCE.writeTo(directory))
        .withUserConfiguration(RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageMatching(MISSING_GROUP_AUTHORIZATION_MESSAGE);
            });
  }

  @Test
  @DisplayName("Guard: it fails, naming group authorisation, when the rules are not loaded")
  void theGuardFailsWhenTheRulesAreNotLoaded() {
    runner(null)
        .withUserConfiguration(FilterRegisteredStandIn.class, RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageMatching(MISSING_GROUP_AUTHORIZATION_MESSAGE);
            });
  }

  @Test
  @DisplayName("Guard: it fails, naming group authorisation, when neither is present")
  void theGuardFailsWhenNeitherIsPresent() {
    runner(null)
        .withUserConfiguration(RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageMatching(MISSING_GROUP_AUTHORIZATION_MESSAGE);
            });
  }
}
