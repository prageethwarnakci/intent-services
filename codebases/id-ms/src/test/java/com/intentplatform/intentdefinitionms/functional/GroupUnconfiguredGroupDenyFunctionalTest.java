package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceDenyFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

/**
 * A group with no entry under {@code unconfiguredDefault: deny} and mode {@code enforce} (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, tasks 2.2 and 2.4; capability {@code
 * id-ms-group-context-filter}; ID-AC-031, ID-AC-034; ADR-021 11.1 step 3, 11.3): every protected
 * route answers {@code 403 GROUP_NOT_AUTHORIZED}, there being no row to hide, and a configured
 * group is unaffected. The application runs with the {@code roles-enforce-deny} rules.
 */
class GroupUnconfiguredGroupDenyFunctionalTest extends GroupEnforceDenyFunctionalTestBase {

  private static final String CALLER = "deny-default-caller";

  private static String token(String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), CALLER);
  }

  static Stream<Arguments> protectedRoutes() {
    String body = "{\"specKey\": \"deny-probe\", \"name\": \"Probe\"}";
    return Stream.of(
        Arguments.of("list", HttpMethod.GET, SPEC_PATH + "?offset=0&limit=20", null),
        Arguments.of("retrieve", HttpMethod.GET, SPEC_PATH + "/no-such-id", null),
        Arguments.of("create", HttpMethod.POST, SPEC_PATH, body),
        Arguments.of("replace draft", HttpMethod.PUT, SPEC_PATH + "/draft/no-such-draft", body),
        Arguments.of("delete draft", HttpMethod.DELETE, SPEC_PATH + "/draft/no-such-draft", null),
        Arguments.of("retire", HttpMethod.DELETE, SPEC_PATH + "/no-such-id", null),
        Arguments.of("hub retrieve", HttpMethod.GET, SPEC_PATH + "/hub/no-such-sub", null));
  }

  private static final String SPEC_PATH = SPEC_BASE;

  @ParameterizedTest(name = "unknown group on {0}")
  @MethodSource("protectedRoutes")
  @DisplayName("Deny default: a group with no entry is 403 GROUP_NOT_AUTHORIZED on every route")
  void anUnknownGroupIsNotAuthorized(String name, HttpMethod method, String path, String body) {
    Request request = Request.with(token("devops")).group(UNCONFIGURED_GROUP);
    if (body != null) {
      request.body(body);
    }

    Reply reply = send(method, path, request);

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertGroupIdNotEchoed(reply, UNCONFIGURED_GROUP);
    check(onlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .group(UNCONFIGURED_GROUP)
        .tokenRoles("devops")
        .policyVersion(FIXTURE.sha256())
        .caller(CALLER);
  }

  @Test
  @DisplayName(
      "Deny default: the group with no entry is refused even when the token holds every role")
  void aTokenWithEveryRoleDoesNotHelp() {
    Reply reply = list(Request.with(token("busops", "devops", "hubops")).group(UNCONFIGURED_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
  }

  @Test
  @DisplayName("Deny default: a configured group is served, and a missing header is still refused")
  void aConfiguredGroupIsServed() {
    Reply served = list(Request.with(token("busops")).group(GROUP_ONE));
    Reply entryRolesOnly =
        list(Request.with(GroupTestTokens.withEmptyRoles(CALLER)).group(GROUP_ONE));
    Reply hubGroupNoHeader = list(Request.with(token("hubops")));

    assertThat(served.status()).isEqualTo(200);
    check(onlyRowFor(served)).decision("ALLOW").grantSource("group").group("g1");
    assertThat(entryRolesOnly.status()).isEqualTo(200);
    assertSecurityErrorResponse(hubGroupNoHeader, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
  }
}
