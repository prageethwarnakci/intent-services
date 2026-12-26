package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupBindingFixtures.BOUND_GROUP;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupBindingFixtures.BOUND_KEY;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupBindingFixtures.EMPTY_LIST_GROUP;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupBindingFixtures.NO_LIST_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupBindingFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingFunctionalTestBase;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A group that owns no key under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.8 and 2.11; capability {@code
 * id-ms-group-binding}, scenarios "A group with no list" and "Nothing bound"; ADR-021 11.3). The
 * application runs with the {@code binding-enforce} rules of {@link GroupBindingFixtures}: {@code
 * g1} ({@code busops}) is bound to {@code hospital-slice}, {@code nolist} ({@code devops}) has no
 * {@code specifications} list and {@code emptylist} ({@code busops}) has an empty one. Both can
 * pass the role rule of a create and a list, and own no key.
 */
class GroupBindingNoListEnforceFunctionalTest extends GroupBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupBindingFixtures.registerRulesPath(registry);
  }

  private static String tokenOf(String group) {
    return NO_LIST_GROUP.equals(group) ? devops() : busops();
  }

  private String listPath(String name) {
    return SPEC_BASE + "?offset=0&limit=20&name=" + name;
  }

  static Stream<Arguments> groupsWithNoKeyAndKeys() {
    return Stream.of(
        Arguments.of(NO_LIST_GROUP, BOUND_KEY),
        Arguments.of(NO_LIST_GROUP, UNBOUND_KEY),
        Arguments.of(EMPTY_LIST_GROUP, BOUND_KEY),
        Arguments.of(EMPTY_LIST_GROUP, UNBOUND_KEY));
  }

  @ParameterizedTest(name = "{0} cannot create {1}")
  @MethodSource("groupsWithNoKeyAndKeys")
  @DisplayName("No list: a group with no list or an empty list is refused every create")
  void aGroupWithNoKeyCannotCreateAnyKey(String group, String key) {
    long records = recordRepository.count();

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(tokenOf(group))
                .group(group)
                .body(GroupAuthorizationFixtures.createBody(key)));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(recordRepository.count()).as("no specification row").isEqualTo(records);
    check(awaitOnlyRowFor(reply))
        .result("FAILURE")
        .decision("DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .group(group);
  }

  @Test
  @DisplayName("No list: a group with a list still creates its key")
  void aGroupWithAListStillCreatesItsKey() {
    Reply reply =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(BOUND_GROUP)
                .body(GroupAuthorizationFixtures.createBody(BOUND_KEY)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
  }

  @ParameterizedTest(name = "{0} lists an empty page")
  @MethodSource("noKeyGroups")
  @DisplayName("No list: a group with no list or an empty list gets an empty page with zero counts")
  void aGroupWithNoKeyGetsAnEmptyPage(String group) {
    String name = markerName("no-list");
    seedDraft(BOUND_KEY, name);
    seedDraft(UNBOUND_KEY, name);

    Reply reply = get(listPath(name), Request.with(tokenOf(group)).group(group));
    Reply bound = get(listPath(name), Request.with(busops()).group(BOUND_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(json(reply)).as("an empty page: %s", reply.shortBody()).isEmpty();
    assertThat(reply.header("X-Total-Count")).isEqualTo("0");
    assertThat(reply.header("X-Result-Count")).isEqualTo("0");
    // The negative half: the bound group sees its own row among the rows of that name.
    assertThat(bound.status()).isEqualTo(200);
    assertThat(bound.header("X-Total-Count")).isEqualTo("1");
  }

  static Stream<String> noKeyGroups() {
    return Stream.of(NO_LIST_GROUP, EMPTY_LIST_GROUP);
  }

  @ParameterizedTest(name = "{0} lists an empty page")
  @MethodSource("noKeyGroups")
  @DisplayName(
      "No list: an empty page is an allow with a visible count of zero, and names no hidden row")
  void anEmptyPageIsAnAllowWithAZeroCount(String group) {
    String name = markerName("no-list-audit");
    seedDraft(BOUND_KEY, name);
    seedDraft(UNBOUND_KEY, name);

    Reply reply = get(listPath(name), Request.with(tokenOf(group)).group(group));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    check(awaitOnlyRowFor(reply)).decision("ALLOW").group(group);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "ALLOW")
        .containsEntry("visibleCount", "0")
        .allSatisfy(
            (key, value) ->
                assertThat(value)
                    .as("no hidden key is named in the log line (%s)", key)
                    .doesNotContain(BOUND_KEY)
                    .doesNotContain(UNBOUND_KEY));
  }

  @ParameterizedTest(name = "{0} cannot see an existing row")
  @MethodSource("noKeyGroups")
  @DisplayName("No list: an existing specification is hidden from a group that owns no key")
  void anExistingRowIsHiddenFromAGroupWithNoKey(String group) {
    Seeded row = seedActive(BOUND_KEY, markerName("no-list-row"));

    Reply byId = get(SPEC_BASE + "/" + row.specId(), Request.with(tokenOf(group)).group(group));
    Reply byDraft =
        get(SPEC_BASE + "/draft/" + row.draftId(), Request.with(tokenOf(group)).group(group));
    Reply owner = get(SPEC_BASE + "/" + row.specId(), Request.with(busops()).group(BOUND_GROUP));

    assertThat(byId.status()).as(byId.shortBody()).isEqualTo(404);
    assertThat(byDraft.status()).as(byDraft.shortBody()).isEqualTo(404);
    assertThat(owner.status()).as("the bound group still sees it").isEqualTo(200);
  }
}
