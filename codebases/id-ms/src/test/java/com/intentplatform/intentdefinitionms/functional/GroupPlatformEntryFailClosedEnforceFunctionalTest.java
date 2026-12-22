package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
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
 * {@code enforce} (OpenSpec change {@code id-ms-group-authorization-phase-4-peer-and-platform},
 * capability {@code id-ms-group-platform-binding}; tasks 2.1 and 2.4). The unbound caller is {@code
 * 403 GROUP_NOT_AUTHORIZED}; an unexpected failure is the governed {@code 500}, so the class still
 * fails closed. The lookup that supplies the entry is {@link GroupPlatformEntryLookup}.
 */
@Import({GroupPlatformEntryLookup.Config.class, PlatformBindingFailureInjection.Config.class})
class GroupPlatformEntryFailClosedEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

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

  private void assertRefusedAsUnbound(Reply reply) {
    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    IdMsAuditRecord row = awaitRow(reply);
    check(row)
        .decision("DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .group(GroupPlatformEntryLookup.PLATFORM_GROUP)
        .caller(CALLER);
    assertThat(row.getPeerIdentity()).as("peer_identity").isNull();
  }

  @Test
  @DisplayName("Platform entry: a read by an unbound caller under enforce is 403 and not served")
  void anUnboundReadIsRefused() {
    Reply reply = list(platform(busops()));

    assertRefusedAsUnbound(reply);
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
  }

  @Test
  @DisplayName("Platform entry: a create by an unbound caller under enforce is 403, nothing stored")
  void anUnboundCreateIsRefusedAndCreatesNothing() {
    long recordsBefore = recordRepository.count();

    Reply reply = post(SPEC_BASE, platform(busops()).body(createBody("Never Created")));

    assertRefusedAsUnbound(reply);
    assertThat(recordRepository.count()).isEqualTo(recordsBefore);
  }

  @Test
  @DisplayName("Platform entry: a failed check is the governed 500 and is never served")
  void aFailedCheckIsTheGovernedFiveHundred() {
    PlatformBindingFailureInjection.arm();

    Reply reply = list(platform(busops()));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(PlatformBindingFailureInjection.reached()).isPositive();
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
    assertThat(rowsFor(reply.correlationId()))
        .as("no audit record, as for any fail-closed 500")
        .isEmpty();
  }

  @Test
  @DisplayName("Platform entry: a create with a failed check is the governed 500, nothing stored")
  void aFailedCheckCreatesNothing() {
    long recordsBefore = recordRepository.count();
    PlatformBindingFailureInjection.arm();

    Reply reply = post(SPEC_BASE, platform(busops()).body(createBody("Never Created")));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(recordRepository.count()).isEqualTo(recordsBefore);
  }

  @Test
  @DisplayName("Platform entry: the log line names a stage and the class, not the message")
  void theLogLineNamesTheStageAndTheClass() {
    PlatformBindingFailureInjection.arm();

    Reply reply = list(platform(busops()));

    List<ILoggingEvent> errors = logs.events("GroupContextFilter", Level.ERROR);
    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getFormattedMessage())
        .matches(
            "Group check failed, the request is refused: stage=token_binding errorType=InjectedFailure"
                + " correlationId="
                + reply.correlationId());
    assertThat(errors.get(0).getThrowableProxy()).as("no stack trace, no message").isNull();
  }

  @Test
  @DisplayName("Platform entry: the control, an ordinary group is served through the same lookup")
  void anOrdinaryGroupIsServedThroughTheSameLookup() {
    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
  }
}
