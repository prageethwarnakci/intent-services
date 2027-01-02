package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.PlatformServiceTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The platform binding under {@code enforce} (issue 1774, step 4; ID MS Specification section 3.15,
 * the header contract row "Set by, internal path", "Roles", "Specification keys" and "Evaluation
 * order"; ID-AC-031, ID-AC-032, ID-AC-034, ID-AC-113 group entry and binding step).
 *
 * <p>A platform entry is honoured only for a token bound to it: its {@code sub} is the entry's peer
 * identity and its {@code iss} equals its {@code sub} (the service decoder has already checked its
 * audience). Such a caller is served unfiltered, with grant source {@code platform} and its name in
 * {@code peerIdentity}. A token that passes authentication and is not bound is {@code 403
 * GROUP_NOT_AUTHORIZED}; a bound token that claims a role outside the entry is {@code 403
 * GROUP_ROLE_MISMATCH}; a bound token with no roles claim holds no role. The wildcard grants
 * nothing to a caller that is not bound, on a list or a single read.
 */
class GroupPlatformBindingEnforceFunctionalTest extends PlatformBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "enforce");
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  // ---- a bound platform token -------------------------------------------------------------------

  @Test
  @DisplayName("Bound: the list is served unfiltered with grant source platform")
  void aBoundPlatformTokenIsServedUnfilteredWithGrantSourcePlatform() {
    String name = markerName("platform-list");
    String first = uniqueKey("platform-a");
    String second = uniqueKey("platform-b");
    seedDraft(first, name);
    seedDraft(second, name);
    seedDraft(ORDINARY_KEY, name);

    Reply reply = get(listPath(name), Request.with(boundToken()).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).containsExactlyInAnyOrder(first, second, ORDINARY_KEY);
    assertThat(reply.header("X-Total-Count")).isEqualTo("3");
    check(awaitOnlyRowFor(reply))
        .decision("ALLOW")
        .reason(null)
        .grantSource("platform")
        .group(PLATFORM_GROUP)
        .caller(PLATFORM_PEER)
        .derivedRoles("busops")
        .tokenRoles("busops");
  }

  @Test
  @DisplayName("Bound: a single read of any key is served, by id and by draft id")
  void aBoundPlatformTokenReadsASingleRowOfAnyKey() {
    String name = markerName("platform-read");
    Seeded active = seedActive(uniqueKey("platform-active"), name);

    Reply byId =
        get(SPEC_BASE + "/" + active.specId(), Request.with(boundToken()).group(PLATFORM_GROUP));
    Reply byDraft =
        get(
            SPEC_BASE + "/draft/" + active.draftId(),
            Request.with(boundToken()).group(PLATFORM_GROUP));

    assertThat(byId.status()).as(byId.shortBody()).isEqualTo(200);
    assertThat(byDraft.status()).as(byDraft.shortBody()).isEqualTo(200);
  }

  @Test
  @DisplayName("Bound: the audit record carries the peer identity the token's sub matched")
  void theAuditRecordCarriesThePeerIdentity() {
    String name = markerName("platform-peer");
    Seeded draft = seedDraft(uniqueKey("platform-peer"), name);

    Reply read =
        get(
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(boundToken()).group(PLATFORM_GROUP));
    Reply list = get(listPath(name), Request.with(boundToken()).group(PLATFORM_GROUP));

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    assertThat(list.status()).as(list.shortBody()).isEqualTo(200);
    assertThat(awaitOnlyRowFor(read).getPeerIdentity()).isEqualTo(PLATFORM_PEER);
    assertThat(awaitOnlyRowFor(list).getPeerIdentity()).isEqualTo(PLATFORM_PEER);
  }

  @Test
  @DisplayName("Bound: a create of any key is allowed by the wildcard")
  void aBoundPlatformTokenCreatesAnyKey() {
    String key = uniqueKey("platform-create");

    Reply reply =
        post(
            SPEC_BASE,
            Request.with(boundToken())
                .group(PLATFORM_GROUP)
                .body("{\"specKey\": \"" + key + "\", \"name\": \"Platform Create\"}"));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertThat(awaitRowsFor(reply))
        .as("the success record carries the decision and the peer identity")
        .allSatisfy(
            row -> {
              assertThat(row.getDecision()).isEqualTo("ALLOW");
              assertThat(row.getGrantSource()).isEqualTo("platform");
              assertThat(row.getPeerIdentity()).isEqualTo(PLATFORM_PEER);
            });
  }

  // ---- roles ------------------------------------------------------------------------------------

  @Test
  @DisplayName("Roles: a token claiming a role outside the entry is 403 GROUP_ROLE_MISMATCH")
  void aTokenClaimingAnExtraRoleIs403GroupRoleMismatch() {
    Reply reply = list(Request.with(boundToken(List.of("busops", "devops"))).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .decision("DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .grantSource("platform")
        .caller(PLATFORM_PEER)
        .tokenRoles("busops", "devops");
    assertThat(row.getPeerIdentity()).isEqualTo(PLATFORM_PEER);
  }

  @Test
  @DisplayName("Roles: a platform token with no roles claim holds no role: 403 INSUFFICIENT_ROLE")
  void aPlatformTokenWithNoRolesClaimIs403InsufficientRole() {
    Reply absent =
        list(Request.with(serviceTokenWithoutRolesClaim(PLATFORM_PEER)).group(PLATFORM_GROUP));
    Reply empty = list(Request.with(boundToken(List.of())).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(absent, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertSecurityErrorResponse(empty, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    IdMsAuditRecord row = awaitOnlyRowFor(absent);
    check(row).decision("ALLOW").grantSource("platform").derivedRoles();
    assertThat(row.getPeerIdentity()).isEqualTo(PLATFORM_PEER);
  }

  @Test
  @DisplayName("Roles: an ordinary entry gives its roles to a service token with no roles claim")
  void anOrdinaryEntryGivesItsRolesToAServiceTokenWithNoRolesClaim() {
    String name = markerName("ordinary-service");
    seedDraft(ORDINARY_KEY, name);

    Reply reply =
        get(
            listPath(name),
            Request.with(serviceTokenWithoutRolesClaim(PLATFORM_PEER)).group(ORDINARY_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).containsExactly(ORDINARY_KEY);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("ALLOW").grantSource("group").derivedRoles("busops");
    assertThat(row.getPeerIdentity()).as("an ordinary entry binds no peer").isNull();
  }

  // ---- a token not bound ------------------------------------------------------------------------

  @Test
  @DisplayName("Not bound: a sub not listed is 403 GROUP_NOT_AUTHORIZED")
  void aSubNotListedIs403GroupNotAuthorized() {
    Reply reply = list(Request.with(personToken()).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .decision("DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .grantSource(null)
        .group(PLATFORM_GROUP)
        .caller(PERSON);
    assertThat(row.getDerivedRoles()).isNull();
    assertThat(row.getPeerIdentity()).isNull();
  }

  @Test
  @DisplayName("Not bound: a token whose iss differs from its listed sub is 403, the sub in audit")
  void aTokenWhoseIssDiffersFromItsSubIs403() {
    Reply reply = list(Request.with(issDiffersFromSubToken()).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("DENY").reason("GROUP_NOT_AUTHORIZED").caller(PLATFORM_PEER);
    assertThat(row.getPeerIdentity()).isNull();
  }

  @Test
  @DisplayName("Control: a listed iss that differs from its sub is an invalid token, 401")
  void aListedIssThatDiffersFromItsSubIs401() {
    String token = PlatformServiceTokens.hs256().subject(PERSON).build();

    Reply reply = list(Request.with(token).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(401);
    assertThat(json(reply).path("reason").asText()).isEqualTo("AUTHENTICATION_REQUIRED");
    assertThat(reply.header("WWW-Authenticate")).startsWith("Bearer");
    assertThat(rowsFor(reply.correlationId()))
        .as("no group decision: the request never reached the group check")
        .allSatisfy(row -> assertThat(row.getDecision()).isNull());
  }

  @Test
  @DisplayName("Not bound: another listed service asserting this platform group is 403")
  void aTokenOfAnotherListedServiceAssertingThisPlatformGroupIs403() {
    Reply other = list(Request.with(otherServiceToken()).group(PLATFORM_GROUP));
    Reply own = list(Request.with(otherServiceToken()).group(OTHER_PLATFORM_GROUP));

    assertSecurityErrorResponse(other, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    check(awaitOnlyRowFor(other)).caller(OTHER_SERVICE).grantSource(null);
    assertThat(own.status()).as("its own platform group: %s", own.shortBody()).isEqualTo(200);
    assertThat(awaitOnlyRowFor(own).getPeerIdentity()).isEqualTo(OTHER_SERVICE);
  }

  @Test
  @DisplayName("Not bound: the binding is checked before the roles, so an extra role is 403 too")
  void theBindingIsCheckedBeforeTheRoles() {
    Reply reply =
        list(
            Request.with(
                    PlatformServiceTokens.hs256Of(OTHER_SERVICE)
                        .roles(List.of("busops", "devops"))
                        .build())
                .group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
  }

  // ---- the wildcard -----------------------------------------------------------------------------

  static Stream<Arguments> unboundCallers() {
    return Stream.of(
        Arguments.of("a person", personToken(), "GROUP_NOT_AUTHORIZED"),
        Arguments.of("iss differs from sub", issDiffersFromSubToken(), "GROUP_NOT_AUTHORIZED"),
        Arguments.of("another listed service", otherServiceToken(), "GROUP_NOT_AUTHORIZED"),
        Arguments.of(
            "the peer with an extra role",
            boundToken(List.of("busops", "devops")),
            "GROUP_ROLE_MISMATCH"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unboundCallers")
  @DisplayName("Wildcard: not honoured for a caller that is not bound, on a list or a single read")
  void aWildcardIsNotHonouredForAnUnboundCaller(String description, String token, String reason) {
    String name = markerName("wildcard-unbound");
    Seeded active = seedActive(uniqueKey("wildcard-unbound"), name);

    Reply list = get(listPath(name), Request.with(token).group(PLATFORM_GROUP));
    Reply byId = get(SPEC_BASE + "/" + active.specId(), Request.with(token).group(PLATFORM_GROUP));
    Reply byDraft =
        get(SPEC_BASE + "/draft/" + active.draftId(), Request.with(token).group(PLATFORM_GROUP));
    Reply create =
        post(
            SPEC_BASE,
            Request.with(token)
                .group(PLATFORM_GROUP)
                .body(
                    "{\"specKey\": \"" + uniqueKey("wildcard") + "\", \"name\": \"Never Made\"}"));
    Reply delete =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + active.draftId(),
            Request.with(token).group(PLATFORM_GROUP).ifMatch(active.draftEtag()));

    for (Reply reply : List.of(list, byId, byDraft, create, delete)) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", reason);
      assertThat(reply.body()).doesNotContain(active.specKey());
    }
    assertThat(list.header("X-Total-Count")).as("no list was served").isNull();
  }

  @Test
  @DisplayName("Wildcard: the list is unfiltered only for the bound platform caller")
  void theWildcardListIsUnfilteredOnlyForTheBoundCaller() {
    String name = markerName("wildcard-contrast");
    String other = uniqueKey("wildcard-other");
    seedDraft(other, name);
    seedDraft(ORDINARY_KEY, name);

    Reply platform = get(listPath(name), Request.with(boundToken()).group(PLATFORM_GROUP));
    Reply ordinary = get(listPath(name), Request.with(personToken()).group(ORDINARY_GROUP));

    assertThat(keysOf(platform)).containsExactlyInAnyOrder(other, ORDINARY_KEY);
    assertThat(keysOf(ordinary)).containsExactly(ORDINARY_KEY);
  }
}
