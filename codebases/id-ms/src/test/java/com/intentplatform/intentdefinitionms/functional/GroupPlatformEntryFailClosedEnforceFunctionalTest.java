package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.SHARED_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupPlatformEntryLookup;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/**
 * A platform entry that reaches the role resolver under {@code enforce} with a token not bound to
 * it (issue 1774, step 4; ID MS Specification section 3.15, the header contract row "Set by,
 * internal path"; ID-AC-034). The entry is placed by {@link GroupPlatformEntryLookup}, so its peer
 * identity is not a listed service name of the loaded policy and no token can be bound to it: every
 * token is verified by the normal decoder, whose {@code iss} is the configured issuer. The check
 * fails closed as a refusal: {@code 403 GROUP_NOT_AUTHORIZED} with the common error body, the
 * entry's roles are not granted, nothing is created or served, and the refusal is a decision of the
 * check, not a failure of it. Before the binding was built, this was the governed {@code 500}; the
 * unit test of the resolver is in the security package.
 */
@Import(GroupPlatformEntryLookup.Config.class)
class GroupPlatformEntryFailClosedEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "platform-entry-caller";

  /** The one peer identity of the entry the lookup places. */
  private static final String PLATFORM_ENTRY_PEER =
      GroupPlatformEntryLookup.platformEntry().peerIdentities().get(0);

  private static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  @Test
  @DisplayName(
      "Platform entry: a read by a token not bound is 403 GROUP_NOT_AUTHORIZED, not served")
  void aReadByATokenNotBoundIsRefusedGroupNotAuthorized() {
    Reply reply = list(Request.with(busops()).group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
    check(onlyRowFor(reply))
        .result("FAILURE")
        .reason("GROUP_NOT_AUTHORIZED")
        .decision("DENY")
        .grantSource(null)
        .group(GroupPlatformEntryLookup.PLATFORM_GROUP);
  }

  @Test
  @DisplayName("Platform entry: a token whose sub is the entry's peer but whose iss differs is 403")
  void aTokenNamingThePeerButIssuedByAnotherIsRefused() {
    Reply reply =
        list(
            Request.with(GroupTestTokens.withRoles(List.of("busops"), PLATFORM_ENTRY_PEER))
                .group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(onlyRowFor(reply).getPeerIdentity()).isNull();
  }

  @Test
  @DisplayName("Platform entry: a create by a token not bound is 403 and creates nothing")
  void aCreateByATokenNotBoundIsRefusedAndCreatesNothing() {
    long recordsBefore = recordRepository.count();

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(GroupPlatformEntryLookup.PLATFORM_GROUP)
                .body("{\"specKey\": \"" + SHARED_KEY + "\", \"name\": \"Never Created\"}"));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(recordRepository.count()).isEqualTo(recordsBefore);
  }

  @Test
  @DisplayName("Platform entry: the refusal is a decision of the check, no failure is logged")
  void theRefusalIsADecisionNotAFailureOfTheCheck() {
    Reply reply = list(Request.with(busops()).group(GroupPlatformEntryLookup.PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(403);
    assertThat(logs.events("GroupContextFilter", Level.ERROR)).isEmpty();
    assertThat(logs.events("GroupContextFilter", Level.WARN)).isEmpty();
  }

  @Test
  @DisplayName("Platform entry: the control, an ordinary group is served through the same lookup")
  void anOrdinaryGroupIsServedThroughTheSameLookup() {
    Reply reply = list(Request.with(busops()).group(GROUP_ONE));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
  }
}
