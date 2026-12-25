package com.intentplatform.intentdefinitionms.authorization;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * The real application, started the way every existing test starts it: no rules path, no profile
 * (OpenSpec change {@code id-ms-group-authorization-phase-1-file-and-chart}, task 2.3; spec "Local
 * run without a path": "ID MS starts and every existing route behaves as before"). It proves the
 * group rules wiring is part of the application itself and that its absence of configuration means
 * group checks are off.
 */
@SpringBootTest
class GroupAuthorizationDefaultWiringTest {

  @Autowired private GroupPolicy policy;
  @Autowired private GroupAuthorizationProperties properties;

  @Test
  @DisplayName("Application: with no rules path the application starts with group checks off")
  void withNoRulesPathTheApplicationStartsWithGroupChecksOff() {
    assertThat(properties.rulesPath()).isNull();
    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.resolve("any-group")).isEmpty();
  }
}
