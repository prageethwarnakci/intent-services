package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_THREE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;

/**
 * A {@code HEAD} request meets the role rule of the {@code GET} of the same route on the roles of
 * the group's entry (ID MS specification 2.1, ID-AC-014 and ID-AC-028; OpenSpec change {@code
 * id-ms-head-requests-role-rules}, task 4.1). Under {@code enforce} the entry's roles replace the
 * token's authorities, so the route rule runs on the replaced authorities. The application runs
 * with the {@code roles-enforce} rules: {@code g1} holds {@code busops}, {@code g2} {@code devops},
 * {@code g3} {@code hubops} only.
 *
 * <p>Each case sends the {@code GET} and the {@code HEAD} of one route as one caller and expects
 * the same status; a refusal is also expected to carry the same reason in the one audit record of
 * the request. A token that claims a role outside the entry is refused by the group check before
 * the route rule is reached, so the cases with a token that matches the entry or has no roles are
 * the ones that run the route rule on the replaced authorities.
 */
class HeadRequestsGroupRolesEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String CALLER = "head-roles-caller";
  private static final String LIST = SPEC_BASE + "?offset=0&limit=20";
  private static final String DRAFT = SPEC_BASE + "/draft/no-such-draft";
  private static final String BY_ID = SPEC_BASE + "/no-such-specification";
  private static final String HUB = SPEC_BASE + "/hub/no-such-subscription";

  static Stream<Arguments> callersOfTheEntriesRoles() {
    return Stream.of(
        // The token claims busops in a group whose entry grants only hubops: refused by the group
        // check, as for the GET.
        Arguments.of(
            "busops token in g3, list", LIST, GROUP_THREE, "busops", 403, "GROUP_ROLE_MISMATCH"),
        // Matching the entry or claiming nothing leaves the route rule to run on the entry's
        // hubops: it lists no hubops for a specification route.
        Arguments.of(
            "hubops token in g3, list", LIST, GROUP_THREE, "hubops", 403, "INSUFFICIENT_ROLE"),
        Arguments.of("no roles in g3, list", LIST, GROUP_THREE, null, 403, "INSUFFICIENT_ROLE"),
        Arguments.of("no roles in g3, draft", DRAFT, GROUP_THREE, null, 403, "INSUFFICIENT_ROLE"),
        Arguments.of("no roles in g3, by id", BY_ID, GROUP_THREE, null, 403, "INSUFFICIENT_ROLE"),
        // The entry's busops is not a hub role.
        Arguments.of("no roles in g1, hub", HUB, GROUP_ONE, null, 403, "INSUFFICIENT_ROLE"),
        // The other half: the entry's roles satisfy the rule of the route.
        Arguments.of("no roles in g1, list", LIST, GROUP_ONE, null, 200, null),
        Arguments.of("no roles in g2, list", LIST, GROUP_TWO, null, 200, null),
        Arguments.of("no roles in g3, hub", HUB, GROUP_THREE, null, 404, null));
  }

  @ParameterizedTest(name = "{0}: {4}")
  @MethodSource("callersOfTheEntriesRoles")
  void aHeadIsAnsweredWithTheStatusOfGetOnTheRolesOfTheEntry(
      String name, String path, String group, String claimedRole, int status, String reason) {
    String token =
        GroupTestTokens.withRoles(claimedRole == null ? List.of() : List.of(claimedRole), CALLER);

    Reply get = send(HttpMethod.GET, path, Request.with(token).group(group));
    Reply head = send(HttpMethod.HEAD, path, Request.with(token).group(group));

    assertThat(get.status()).as("GET status: %s", get.shortBody()).isEqualTo(status);
    assertThat(head.status()).as("HEAD status").isEqualTo(status);
    assertThat(head.body()).as("HEAD body").isNullOrEmpty();
    if (reason == null) {
      // A request the rules let through has no refusal to compare.
      return;
    }
    assertThat(json(get).path("reason").asText()).as("GET reason").isEqualTo(reason);
    assertThat(head.header("X-Platform-Extension")).isEqualTo(get.header("X-Platform-Extension"));
    assertThat(head.header("Content-Type")).isEqualTo(get.header("Content-Type"));
    assertThat(head.header("X-Total-Count")).as("a refusal carries no count").isNull();
    IdMsAuditRecord getRecord = onlyRowFor(get);
    IdMsAuditRecord headRecord = onlyRowFor(head);
    check(headRecord).result("FAILURE").reason(reason).group(group).caller(CALLER);
    assertThat(headRecord)
        .usingRecursiveComparison()
        .comparingOnlyFields(
            "result",
            "reasonCode",
            "callerIdentity",
            "groupId",
            "decision",
            "grantSource",
            "policyVersion",
            "tokenRoles",
            "derivedRoles",
            "resourceId")
        .isEqualTo(getRecord);
  }
}
