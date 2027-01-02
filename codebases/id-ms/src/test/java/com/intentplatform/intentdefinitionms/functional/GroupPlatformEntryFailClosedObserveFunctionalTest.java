package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.functional.support.GroupObserveFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/**
 * A platform entry that reaches the role resolver under {@code observe} with a token not bound to
 * it (issue 1774, step 4; ID MS Specification section 3.15, "Modes"; ID-AC-031 observe clause). The
 * entry is placed by {@link GroupPlatformEntryLookup}, so no token can be bound to it. The would-be
 * refusal is recorded as {@code OBSERVE_DENY} with reason {@code GROUP_NOT_AUTHORIZED} and the
 * request is served as it would be with group checks off; the entry's roles are not granted. Before
 * the binding was built, the resolver failed closed by throwing, and the failure was logged.
 */
@Import(GroupPlatformEntryLookup.Config.class)
class GroupPlatformEntryFailClosedObserveFunctionalTest extends GroupObserveFunctionalTestBase {

  private static final String CALLER = "platform-entry-caller";

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @Test
  @DisplayName("Platform entry: a read under observe is served as before and records OBSERVE_DENY")
  void aReadIsServedAsBeforeAndRecordsObserveDeny() {
    Reply reply = list(Request.with(busops()).group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("INTERNAL_ERROR").doesNotContain("GROUP_");
    check(onlyRowFor(reply))
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .grantSource(null)
        .group(GroupPlatformEntryLookup.PLATFORM_GROUP);
    assertThat(logs.events("GroupContextFilter", Level.WARN))
        .as("a would-be refusal is a decision, not a failure of the check")
        .isEmpty();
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
