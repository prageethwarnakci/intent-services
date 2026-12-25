package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/**
 * A platform entry that reaches the role resolver under {@code observe} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 4; ADR-021 11.6 as
 * amended): the resolver fails closed by throwing, which under {@code observe} is logged and the
 * request is served as it was before the filter. The entry's roles are not granted, and nothing in
 * the answer or the log line holds the failure's message. The lookup that supplies the entry is
 * {@link GroupPlatformEntryLookup}.
 */
@Import(GroupPlatformEntryLookup.Config.class)
class GroupPlatformEntryFailClosedObserveFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String CALLER = "platform-entry-caller";

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @Test
  @DisplayName("Platform entry: a read under observe is served as before and the failure is logged")
  void aReadIsServedAsBeforeAndTheFailureIsLogged() {
    Reply reply = list(Request.with(busops()).group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("INTERNAL_ERROR").doesNotContain("GROUP_");
    List<ILoggingEvent> warnings = logs.events("GroupContextFilter", Level.WARN);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.get(0).getFormattedMessage())
        .isEqualTo(
            "Group check failed, the request goes on as before: stage=roles"
                + " errorType=IllegalStateException correlationId="
                + reply.correlationId());
    assertThat(warnings.get(0).getThrowableProxy()).as("no stack trace, no message").isNull();
    assertThat(logs.events("GroupContextFilter", Level.ERROR)).isEmpty();
  }

  @Test
  @DisplayName("Platform entry: a create under observe is served as before")
  void aCreateIsServedAsBefore() {
    long recordsBefore = recordRepository.count();

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(GroupTestTokens.withRoles(List.of("devops"), CALLER))
                .group(GroupPlatformEntryLookup.PLATFORM_GROUP)
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Created As Before\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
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
