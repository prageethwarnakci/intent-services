package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.PLATFORM_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.SERVICE;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.platformIssuedToken;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.serviceToken;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Under {@code observe} an unbound platform group is audited and the request proceeds (OpenSpec
 * change {@code id-ms-group-authorization-phase-4-peer-and-platform}, task 2.2).
 */
class PlatformBindingObserveFunctionalTest extends GroupBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    PlatformBindingRules.register(registry, PlatformBindingRules.OBSERVE);
  }

  @ParameterizedTest(name = "sub \"{0}\" issued by the platform issuer")
  @ValueSource(strings = {CALLER, SERVICE})
  @DisplayName("Observe: an unbound token is one OBSERVE_DENY record and the list is served")
  void anUnboundReadProceedsAndIsAudited(String subject) {
    String name = markerName("platform-observe");
    seedDraft(UNBOUND_KEY, name);

    Reply reply =
        get(
            SPEC_BASE + "?offset=0&limit=20&name=" + name,
            Request.with(platformIssuedToken(subject, "devops")).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.header("X-Total-Count")).isEqualTo("1");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .group(PLATFORM_GROUP)
        .caller(subject);
    assertThat(row.getPeerIdentity()).isNull();
    assertThat(logs.events("GroupContextFilter", Level.WARN))
        .as("a decision, not a failure of the check")
        .isEmpty();
  }

  @Test
  @DisplayName("Observe: an unbound create proceeds as before and is audited")
  void anUnboundCreateProceeds() {
    long recordsBefore = recordRepository.count();

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(platformIssuedToken(CALLER, "devops"))
                .group(PLATFORM_GROUP)
                .body(GroupAuthorizationFixtures.createBody(KEY_OF_GROUP_ONE)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    check(awaitOnlyRowFor(reply)).decision("OBSERVE_DENY").reason("GROUP_NOT_AUTHORIZED");
  }

  @Test
  @DisplayName("Observe: the control, a bound token is OBSERVE_ALLOW with the matched name")
  void aBoundTokenIsAnObservedAllow() {
    Reply reply = list(Request.with(serviceToken(SERVICE, "devops")).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("OBSERVE_ALLOW").grantSource("platform").caller(SERVICE);
    assertThat(row.getPeerIdentity()).isEqualTo(SERVICE);
  }
}
