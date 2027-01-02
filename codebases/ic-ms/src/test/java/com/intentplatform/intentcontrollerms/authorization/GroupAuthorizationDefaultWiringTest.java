package com.intentplatform.intentcontrollerms.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Mode;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The real application, started the way every existing test starts it: no rules path, no profile
 * (OpenSpec change {@code ic-ms-group-authorization-build}, task 2.2; capability {@code
 * ic-ms-group-rules-file}, scenario "No path outside prod": "it starts with mode off and behaves as
 * before"). It proves the group rules wiring is part of the application itself, not only of the
 * test contexts of this package, and that its absence of configuration means group checks are off.
 */
@SpringBootTest
class GroupAuthorizationDefaultWiringTest {

  /** {@code sha256} of zero bytes: the version of an instance with no rules file. */
  private static final String SHA256_OF_ZERO_BYTES =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  @Autowired private GroupPolicy policy;
  @Autowired private GroupAuthorizationProperties properties;
  @Autowired private MeterRegistry meterRegistry;

  @Test
  @DisplayName("Application: with no rules path the application starts with group checks off")
  void withNoRulesPathTheApplicationStartsWithGroupChecksOff() {
    assertThat(properties.rulesPath()).isNull();
    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.resolve("any-group")).isEmpty();
  }

  @Test
  @DisplayName("Application: the policy-info metric is registered on the application's registry")
  void thePolicyInfoMetricIsRegisteredOnTheApplicationsRegistry() {
    Gauge gauge =
        meterRegistry
            .find("ic_ms_group_authorization_policy_info")
            .tag("hash", SHA256_OF_ZERO_BYTES)
            .gauge();

    assertThat(gauge).as("the gauge of an instance with no rules file").isNotNull();
    assertThat(gauge.value()).isEqualTo(1.0);
    assertThat(meterRegistry.find("ic_ms_group_authorization_policy_info").meters()).hasSize(1);
  }
}
