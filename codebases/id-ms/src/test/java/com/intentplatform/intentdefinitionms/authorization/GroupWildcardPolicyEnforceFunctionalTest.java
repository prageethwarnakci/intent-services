package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingFunctionalTestBase;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A {@code *} entry on a policy built directly (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.8 and 2.11; capability {@code
 * id-ms-group-binding}: "or the group to hold {@code *}", and a group holding {@code *} "SHALL see
 * the unfiltered list"). The rules loader refuses {@code *} in an ordinary entry, and a platform
 * entry does not reach request handling with its roles until the binding check exists, so the
 * policy is built by hand with the package-private constructor and replaces the loaded one for the
 * whole application: the filter, the lookup and the binding all read it.
 *
 * <p>The policy is in mode {@code enforce}. {@code wild} (an ordinary entry holding {@code *},
 * roles {@code busops} and {@code devops}) meets no binding; {@code g1} ({@code busops}, bound to
 * {@code hospital-slice}) in the same policy still does. Only the last test fails on today's code;
 * the rest pass today and keep passing, as the negative half of the binding tests.
 */
@Import(GroupWildcardPolicyEnforceFunctionalTest.DirectPolicy.class)
class GroupWildcardPolicyEnforceFunctionalTest extends GroupBindingFunctionalTestBase {

  private static final String WILD = "wild";
  private static final String BOUND = "g1";

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    // The loaded policy is replaced by the primary one below; the file only has to be valid.
    GroupAuthorizationFixtures.registerRulesPath(registry, Fixture.ENFORCE);
  }

  /** The policy built directly: one group holds {@code *}, one is bound to a single key. */
  @TestConfiguration(proxyBeanMethods = false)
  static class DirectPolicy {

    @Bean
    @Primary
    GroupPolicy directGroupPolicy() {
      Map<String, GroupPolicy.Entry> entries =
          Map.of(
              WILD,
              new GroupPolicy.Entry(
                  WILD,
                  EnumSet.of(GroupPolicy.Role.BUSOPS, GroupPolicy.Role.DEVOPS),
                  List.of("*"),
                  List.of(),
                  false,
                  List.of()),
              BOUND,
              new GroupPolicy.Entry(
                  BOUND,
                  EnumSet.of(GroupPolicy.Role.BUSOPS),
                  List.of(KEY_OF_GROUP_ONE),
                  List.of(),
                  false,
                  List.of()));
      return new GroupPolicy(
          GroupPolicy.Mode.ENFORCE,
          GroupPolicy.UnconfiguredDefault.COARSE_ONLY,
          "0".repeat(64),
          entries);
    }
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  @Test
  @DisplayName("Wildcard: a group holding * creates a key that no list names")
  void aWildcardGroupCreatesAnyKey() {
    Reply reply =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(WILD)
                .body(GroupAuthorizationFixtures.createBody(UNBOUND_KEY)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    check(awaitOnlyRowFor(reply)).decision("ALLOW").grantSource("group").group(WILD);
  }

  @Test
  @DisplayName("Wildcard: a group holding * sees every row and an unfiltered list")
  void aWildcardGroupSeesEveryRowAndAnUnfilteredList() {
    String name = markerName("wildcard-list");
    Seeded hospital = seedActive(KEY_OF_GROUP_ONE, name);
    Seeded campus = seedActive(KEY_OF_GROUP_TWO, name);
    seedDraft(UNBOUND_KEY, name);

    Reply first = get(SPEC_BASE + "/" + hospital.specId(), Request.with(busops()).group(WILD));
    Reply second =
        get(SPEC_BASE + "/draft/" + campus.draftId(), Request.with(busops()).group(WILD));
    Reply list =
        get(SPEC_BASE + "?offset=0&limit=20&name=" + name, Request.with(busops()).group(WILD));

    assertThat(first.status()).as(first.shortBody()).isEqualTo(200);
    assertThat(second.status()).as(second.shortBody()).isEqualTo(200);
    assertThat(list.status()).as(list.shortBody()).isEqualTo(200);
    assertThat(keysOf(list)).hasSize(3);
    assertThat(list.header("X-Total-Count")).isEqualTo("3");
    assertThat(list.header("X-Result-Count")).isEqualTo("3");
  }

  @Test
  @DisplayName("Wildcard: an ordinary entry in the same policy is still bound")
  void anOrdinaryEntryInTheSamePolicyIsStillBound() {
    String name = markerName("wildcard-contrast");
    seedDraft(KEY_OF_GROUP_ONE, name);
    seedDraft(UNBOUND_KEY, name);

    Reply unbound =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(BOUND)
                .body(GroupAuthorizationFixtures.createBody(UNBOUND_KEY)));
    Reply list =
        get(SPEC_BASE + "?offset=0&limit=20&name=" + name, Request.with(busops()).group(BOUND));

    assertSecurityErrorResponse(unbound, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(keysOf(list))
        .as("only the key g1 is bound to: %s", list.shortBody())
        .containsExactly(KEY_OF_GROUP_ONE);
  }
}
