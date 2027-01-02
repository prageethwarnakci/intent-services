package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The group-authorisation status in the real application (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.17), started with the {@code observe} fixture.
 * It also shows that the fixtures are usable from a {@code functional} test, which is how the
 * filter, binding and audit tests of the next batches start the application with a rules file.
 *
 * <p>That the filter is registered in this application is checked once the filter exists (next test
 * batch); the status is a bean of the application, not an HTTP route.
 */
class GroupAuthorizationStatusFunctionalTest extends FunctionalTestBase {

  @Autowired private GroupAuthorizationStatus status;
  @Autowired private GroupPolicy policy;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, Fixture.OBSERVE);
  }

  @Test
  @DisplayName("Status: the application reports the rules loaded, the observe mode and the hash")
  void theApplicationReportsTheRulesLoadedTheModeAndTheHash() {
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(status.policyVersion()).isEqualTo(Fixture.OBSERVE.sha256());
  }

  @Test
  @DisplayName("Status: it agrees with the policy the application holds and names no other mode")
  void itAgreesWithThePolicyTheApplicationHolds() {
    assertThat(status.mode()).isEqualTo(policy.mode()).isNotEqualTo(Mode.OFF);
    assertThat(status.policyVersion())
        .isEqualTo(policy.policyVersion())
        .isNotEqualTo(Fixture.ENFORCE.sha256());
  }
}
