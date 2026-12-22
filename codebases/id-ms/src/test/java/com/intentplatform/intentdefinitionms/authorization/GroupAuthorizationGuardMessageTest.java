package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runner;
import static com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationContexts.runnerFor;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * The failure message of the group-authorisation guard names the half that is missing (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, task 2.17; capability {@code
 * id-ms-group-authorization-status}, scenario "A guard reads it": the guard "fails with a message
 * naming the missing group authorisation"). A guard that only said group authorisation was missing
 * would send an operator to the wrong half: the filter that is not registered is a build problem,
 * the rules that are not loaded are a mounting problem.
 *
 * <p>The messages say {@code not registered} for the filter and {@code not loaded} for the rules;
 * the half that is present is not described as missing. The guard is a start-up check that follows
 * the security chain, as in {@link GroupAuthorizationStatusTest}.
 */
class GroupAuthorizationGuardMessageTest {

  record FilterStandIn() {}

  @TestConfiguration(proxyBeanMethods = false)
  static class FilterRegisteredStandIn {

    @Bean
    FilterStandIn filterStandIn(GroupAuthorizationStatus status) {
      status.markFilterRegistered();
      return new FilterStandIn();
    }
  }

  record GuardPassed() {}

  @TestConfiguration(proxyBeanMethods = false)
  static class RequiringGuard {

    @Bean
    GuardPassed requiringGuard(
        GroupAuthorizationStatus status, ObjectProvider<FilterStandIn> chainFilter) {
      chainFilter.getIfAvailable();
      status.requireGroupAuthorization();
      return new GuardPassed();
    }
  }

  @Test
  @DisplayName(
      "Guard message: with the filter not registered it says not registered, not not loaded")
  void theMessageNamesTheFilterWhenItIsNotRegistered(@TempDir Path directory) {
    runnerFor(Fixture.ENFORCE.writeTo(directory))
        .withUserConfiguration(RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageContaining("not registered")
                  .message()
                  .doesNotContain("not loaded");
            });
  }

  @Test
  @DisplayName("Guard message: with the rules not loaded it says not loaded, not not registered")
  void theMessageNamesTheRulesWhenTheyAreNotLoaded() {
    runner(null)
        .withUserConfiguration(FilterRegisteredStandIn.class, RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageContaining("not loaded")
                  .message()
                  .doesNotContain("not registered");
            });
  }

  @Test
  @DisplayName("Guard message: with neither present it names both")
  void theMessageNamesBothWhenNeitherIsPresent() {
    runner(null)
        .withUserConfiguration(RequiringGuard.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageContaining("not registered")
                  .hasMessageContaining("not loaded");
            });
  }

  @Test
  @DisplayName("Guard message: with both present the guard passes and there is no message")
  void withBothPresentThereIsNoMessage(@TempDir Path directory) {
    runnerFor(Fixture.OBSERVE.writeTo(directory))
        .withUserConfiguration(FilterRegisteredStandIn.class, RequiringGuard.class)
        .run(context -> assertThat(context).hasNotFailed());
  }
}
