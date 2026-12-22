package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingFailureInjection;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.time.Duration;
import java.util.List;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/**
 * A platform entry asserted by a caller it does not list, and a failure of the binding check, under
 * {@code observe} (OpenSpec change {@code id-ms-group-authorization-phase-4-peer-and-platform},
 * capability {@code id-ms-group-platform-binding}; tasks 2.2 and 2.4). The unbound caller is
 * audited as {@code OBSERVE_DENY} and the request proceeds; an unexpected failure is logged and the
 * request proceeds. The lookup that supplies the entry is {@link GroupPlatformEntryLookup}.
 */
@Import({GroupPlatformEntryLookup.Config.class, PlatformBindingFailureInjection.Config.class})
class GroupPlatformEntryFailClosedObserveFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String CALLER = "platform-entry-caller";

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private static Request platform(String token) {
    return Request.with(token).group(GroupPlatformEntryLookup.PLATFORM_GROUP);
  }

  private static String createBody(String name) {
    return "{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"" + name + "\"}";
  }

  private IdMsAuditRecord awaitRow(Reply reply) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(rowsFor(reply.correlationId())).isNotEmpty());
    return onlyRowFor(reply);
  }

  @AfterEach
  void disarm() {
    PlatformBindingFailureInjection.disarm();
  }

  private void assertAuditedAsUnbound(Reply reply) {
    IdMsAuditRecord row = awaitRow(reply);
    check(row)
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .group(GroupPlatformEntryLookup.PLATFORM_GROUP)
        .caller(CALLER);
    assertThat(row.getPeerIdentity()).as("peer_identity").isNull();
    assertThat(logs.events("GroupContextFilter", Level.WARN))
        .as("a decision, not a failure of the check")
        .isEmpty();
  }

  @Test
  @DisplayName("Platform entry: an unbound read under observe is served and audited OBSERVE_DENY")
  void anUnboundReadIsServedAndAudited() {
    Reply reply = list(platform(busops()));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("INTERNAL_ERROR").doesNotContain("GROUP_");
    assertAuditedAsUnbound(reply);
  }

  @Test
  @DisplayName("Platform entry: an unbound create under observe proceeds and is audited")
  void anUnboundCreateIsServedAndAudited() {
    long recordsBefore = recordRepository.count();

    // devops is outside the entry's roles: the binding is decided before the roles are.
    Reply reply =
        post(
            SPEC_BASE,
            platform(GroupTestTokens.withRoles(List.of("devops"), CALLER))
                .body(createBody("Created As Before")));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
    assertAuditedAsUnbound(reply);
  }

  @Test
  @DisplayName("Platform entry: a failed check under observe is logged and the read is served")
  void aFailedCheckIsLoggedAndTheReadProceeds() {
    PlatformBindingFailureInjection.arm();

    Reply reply = list(platform(busops()));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(PlatformBindingFailureInjection.reached()).isPositive();
    assertThat(reply.body()).doesNotContain("INTERNAL_ERROR").doesNotContain("GROUP_");
    List<ILoggingEvent> warnings = logs.events("GroupContextFilter", Level.WARN);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0).getFormattedMessage())
        .matches(
            "Group check failed, the request goes on as before: stage=token_binding"
                + " errorType=InjectedFailure correlationId="
                + reply.correlationId());
    assertThat(warnings.get(0).getThrowableProxy()).as("no stack trace, no message").isNull();
    assertThat(logs.events("GroupContextFilter", Level.ERROR)).isEmpty();
  }

  @Test
  @DisplayName("Platform entry: a failed check under observe leaves a create as before")
  void aFailedCheckLeavesACreateAsBefore() {
    long recordsBefore = recordRepository.count();
    PlatformBindingFailureInjection.arm();

    Reply reply =
        post(
            SPEC_BASE,
            platform(GroupTestTokens.withRoles(List.of("devops"), CALLER))
                .body(createBody("Created Despite Failure")));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(PlatformBindingFailureInjection.reached()).isPositive();
    assertThat(recordRepository.count()).isEqualTo(recordsBefore + 1);
  }

  @Test
  @DisplayName(
      "Platform entry: the control, an ordinary group is evaluated through the same lookup")
  void anOrdinaryGroupIsEvaluatedThroughTheSameLookup() {
    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(logs.events("GroupContextFilter", Level.WARN)).isEmpty();
    assertThat(onlyRowFor(reply).getDecision()).isEqualTo("OBSERVE_ALLOW");
  }
}
