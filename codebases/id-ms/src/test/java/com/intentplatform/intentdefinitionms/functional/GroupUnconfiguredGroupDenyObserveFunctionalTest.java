package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupObserveDenyFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A group with no entry under {@code unconfiguredDefault: deny} and mode {@code observe} (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, tasks 2.3 and 2.4; capability {@code
 * id-ms-group-context-filter}, scenario "Observe never denies"; ID-AC-033): the request is answered
 * as before and one record carries the would-be {@code OBSERVE_DENY} with reason {@code
 * GROUP_NOT_AUTHORIZED}. The application runs with the {@code roles-observe-deny} rules.
 */
class GroupUnconfiguredGroupDenyObserveFunctionalTest extends GroupObserveDenyFunctionalTestBase {

  private static final String CALLER = "observe-deny-caller";

  @Test
  @DisplayName(
      "Observe, deny default: a group with no entry is answered as before, with the would-be denial")
  void anUnknownGroupIsAnsweredAsBeforeWithTheWouldBeDenial() {
    Reply reply =
        list(
            Request.with(GroupTestTokens.withRoles(List.of("busops"), CALLER))
                .group(UNCONFIGURED_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_");
    check(onlyRowFor(reply))
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .group(UNCONFIGURED_GROUP)
        .tokenRoles("busops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName("Observe, deny default: a configured group would be allowed")
  void aConfiguredGroupWouldBeAllowed() {
    Reply reply =
        list(Request.with(GroupTestTokens.withRoles(List.of("busops"), CALLER)).group(GROUP_ONE));

    assertThat(reply.status()).isEqualTo(200);
    check(onlyRowFor(reply)).decision("OBSERVE_ALLOW").grantSource("group").group("g1");
  }
}
