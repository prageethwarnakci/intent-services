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
 * A {@code *} entry that is not a platform entry, on a policy built directly (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, tasks 2.8 and 2.11; issue 1774, step 4; ID MS
 * Specification section 3.15, "Specification keys": only an entry marked as a platform integration
 * may hold the wildcard key, and it is honoured only for a service token bound to it). The rules
 * loader refuses {@code *} in an ordinary entry, so the policy is built by hand with the
 * package-private constructor and replaces the loaded one for the whole application: the filter,
 * the lookup and the binding all read it.
 *
 * <p>The policy is in mode {@code enforce}. {@code wild} (an ordinary entry holding {@code *},
 * roles {@code busops} and {@code devops}) gets nothing from the wildcard: it creates no key and
 * sees no row. {@code g1} ({@code busops}, bound to {@code hospital-slice}) in the same policy is
 * still bound. The wildcard of a platform entry, for a bound token, is in {@code
 * GroupPlatformBindingEnforceFunctionalTest}. Before the binding was built, {@code wild} was served
 * as if the wildcard were honoured.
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
  @DisplayName("Wildcard: an ordinary entry holding * creates no key through it")
  void anOrdinaryEntryHoldingTheWildcardCreatesNoKey() {
    Reply reply =
        post(
            SPEC_BASE,
            Request.with(busops())
                .group(WILD)
                .body(GroupAuthorizationFixtures.createBody(UNBOUND_KEY)));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    check(awaitOnlyRowFor(reply))
        .decision("DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .grantSource("group")
        .group(WILD);
  }

  @Test
  @DisplayName("Wildcard: an ordinary entry holding * sees no row and an empty list")
  void anOrdinaryEntryHoldingTheWildcardSeesNoRowAndAnEmptyList() {
    String name = markerName("wildcard-list");
    Seeded hospital = seedActive(KEY_OF_GROUP_ONE, name);
    Seeded campus = seedActive(KEY_OF_GROUP_TWO, name);
    seedDraft(UNBOUND_KEY, name);

    Reply first = get(SPEC_BASE + "/" + hospital.specId(), Request.with(busops()).group(WILD));
    Reply second =
        get(SPEC_BASE + "/draft/" + campus.draftId(), Request.with(busops()).group(WILD));
    Reply list =
        get(SPEC_BASE + "?offset=0&limit=20&name=" + name, Request.with(busops()).group(WILD));

    assertThat(first.status()).as(first.shortBody()).isEqualTo(404);
    assertThat(second.status()).as(second.shortBody()).isEqualTo(404);
    assertThat(list.status()).as(list.shortBody()).isEqualTo(200);
    assertThat(keysOf(list)).isEmpty();
    assertThat(list.header("X-Total-Count")).isEqualTo("0");
    assertThat(list.header("X-Result-Count")).isEqualTo("0");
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
