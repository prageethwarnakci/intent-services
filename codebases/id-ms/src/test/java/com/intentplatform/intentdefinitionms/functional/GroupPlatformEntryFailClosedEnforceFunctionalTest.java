package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/**
 * A platform entry that reaches the role resolver under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 4; ADR-021 11.6 as
 * amended): the resolver fails closed, so the request is the governed {@code 500 INTERNAL_ERROR}
 * with reason {@code UNEXPECTED_ERROR} and the common headers, the entry's roles are not granted,
 * nothing is created, and the log line names the stage and the class of the failure, not its
 * message. The lookup that supplies the entry is {@link GroupPlatformEntryLookup}; the unit test of
 * the resolver is in the security package.
 */
@Import(GroupPlatformEntryLookup.Config.class)
class GroupPlatformEntryFailClosedEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "platform-entry-caller";

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @Test
  @DisplayName("Platform entry: a read under enforce is the governed 500 and is never served")
  void aReadIsTheGovernedFiveHundred() {
    Reply reply = list(Request.with(busops()).group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
    assertThat(rowsFor(reply.correlationId()))
        .as("no audit record, as for any fail-closed 500")
        .isEmpty();
  }

  @Test
  @DisplayName("Platform entry: a create under enforce is the governed 500 and creates nothing")
  void aCreateIsTheGovernedFiveHundredAndCreatesNothing() {
    long recordsBefore = recordRepository.count();

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(GroupPlatformEntryLookup.PLATFORM_GROUP)
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Never Created\"}"));

    assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
    assertThat(recordRepository.count()).isEqualTo(recordsBefore);
  }

  @Test
  @DisplayName("Platform entry: the log line names the roles stage and the class, not the message")
  void theLogLineNamesTheStageAndTheClass() {
    Reply reply = list(Request.with(busops()).group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    List<ILoggingEvent> errors = logs.events("GroupContextFilter", Level.ERROR);
    assertThat(errors).hasSize(1);
    assertThat(errors.get(0).getFormattedMessage())
        .isEqualTo(
            "Group check failed, the request is refused: stage=roles"
                + " errorType=IllegalStateException correlationId="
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
