package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNBOUND_KEY;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.LIMITED_PLATFORM_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.OTHER_SERVICE;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.PLATFORM_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.SERVICE;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.WIDE_PLATFORM_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.WIDE_SERVICE;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.platformIssuedToken;
import static com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules.serviceToken;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.functional.support.GroupBindingFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingRules;
import com.intentplatform.intentdefinitionms.functional.support.ServiceTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A platform group is honoured only for a bound service token, under {@code enforce} (OpenSpec
 * change {@code id-ms-group-authorization-phase-4-peer-and-platform}, tasks 2.1 and 2.2; capability
 * {@code id-ms-group-platform-binding}; ID-AC-031 and the service side of ID-AC-032).
 */
class PlatformBindingEnforceFunctionalTest extends GroupBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    PlatformBindingRules.register(registry, PlatformBindingRules.ENFORCE);
  }

  private static String bound() {
    return serviceToken(SERVICE, "devops");
  }

  private Reply listByName(String token, String group, String name) {
    return get(SPEC_BASE + "?offset=0&limit=20&name=" + name, Request.with(token).group(group));
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  private void assertRefusedAsUnbound(Reply reply, String caller) {
    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("DENY").reason("GROUP_NOT_AUTHORIZED").group(PLATFORM_GROUP).caller(caller);
    assertThat(row.getPeerIdentity()).as("peer_identity").isNull();
  }

  // ---- the bound token -------------------------------------------------------------------------

  @Test
  @DisplayName("Bound token: the lookup is unfiltered, granted as platform, and names the peer")
  void theBoundTokenReadsAnUnfilteredList() {
    String name = markerName("platform-list");
    seedDraft(KEY_OF_GROUP_ONE, name);
    seedDraft(KEY_OF_GROUP_TWO, name);
    seedDraft(UNBOUND_KEY, name);

    Reply reply = listByName(bound(), PLATFORM_GROUP, name);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply))
        .containsExactlyInAnyOrder(KEY_OF_GROUP_ONE, KEY_OF_GROUP_TWO, UNBOUND_KEY);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .decision("ALLOW")
        .grantSource("platform")
        .group(PLATFORM_GROUP)
        .caller(SERVICE)
        .tokenRoles("devops")
        .derivedRoles("devops");
    assertThat(row.getPeerIdentity()).as("peer_identity").isEqualTo(SERVICE);
  }

  @Test
  @DisplayName("Bound token: a wildcard read of a specification is audited with * as the key")
  void aWildcardMatchIsAudited() {
    Seeded seeded = seedDraft(UNBOUND_KEY, markerName("platform-wildcard"));

    Reply reply =
        get(SPEC_BASE + "/draft/" + seeded.draftId(), Request.with(bound()).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("ALLOW").grantSource("platform").group(PLATFORM_GROUP);
    assertThat(row.getPeerIdentity()).as("peer_identity").isEqualTo(SERVICE);
    assertThat(row.getSpecKey()).as("evaluated key").isEqualTo("*");
  }

  @Test
  @DisplayName("Bound token: a platform entry without the wildcard is still bound to its keys")
  void aLimitedPlatformEntryGrantsOnlyItsKeys() {
    String name = markerName("platform-limited");
    Seeded own = seedDraft(KEY_OF_GROUP_ONE, name);
    Seeded other = seedDraft(KEY_OF_GROUP_TWO, name);
    String token = serviceToken(OTHER_SERVICE, "busops");

    Reply read =
        get(
            SPEC_BASE + "/draft/" + own.draftId(),
            Request.with(token).group(LIMITED_PLATFORM_GROUP));
    Reply hidden =
        get(
            SPEC_BASE + "/draft/" + other.draftId(),
            Request.with(token).group(LIMITED_PLATFORM_GROUP));
    Reply list = listByName(token, LIMITED_PLATFORM_GROUP, name);

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    assertThat(hidden.status()).as(hidden.shortBody()).isEqualTo(404);
    assertThat(keysOf(list)).containsExactly(KEY_OF_GROUP_ONE);
    IdMsAuditRecord row = awaitOnlyRowFor(read);
    check(row).decision("ALLOW").grantSource("platform").group(LIMITED_PLATFORM_GROUP);
    assertThat(row.getPeerIdentity()).isEqualTo(OTHER_SERVICE);
    assertThat(row.getSpecKey()).isEqualTo(KEY_OF_GROUP_ONE);
  }

  @Test
  @DisplayName("Bound token: a role outside the entry is 403 GROUP_ROLE_MISMATCH")
  void aTokenThatClaimsTooMuchIsRefused() {
    String token = serviceToken(SERVICE, "devops", "busops");

    Reply reply = list(Request.with(token).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_ROLE_MISMATCH");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    assertThat(row.getPeerIdentity()).as("peer_identity").isEqualTo(SERVICE);
    check(row)
        .decision("DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .group(PLATFORM_GROUP)
        .caller(SERVICE)
        .grantSource("platform")
        .tokenRoles("busops", "devops")
        .derivedRoles("devops");
  }

  // ---- the token's roles, within the entry's ---------------------------------------------------

  @Test
  @DisplayName("Bound token: it holds the roles it claims, not every role of its entry")
  void aBoundTokenHoldsOnlyTheRolesItClaims() {
    Seeded seeded = seedDraft(KEY_OF_GROUP_ONE, markerName("platform-wide"));
    String token = serviceToken(WIDE_SERVICE, "busops");
    RowState before = stateOfDraft(seeded.draftId());

    Reply read =
        get(
            SPEC_BASE + "/draft/" + seeded.draftId(),
            Request.with(token).group(WIDE_PLATFORM_GROUP));
    Reply delete =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + seeded.draftId(),
            Request.with(token).group(WIDE_PLATFORM_GROUP).ifMatch(seeded.draftEtag()));

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    IdMsAuditRecord row = awaitOnlyRowFor(read);
    check(row)
        .decision("ALLOW")
        .grantSource("platform")
        .group(WIDE_PLATFORM_GROUP)
        .tokenRoles("busops")
        .derivedRoles("busops");
    assertThat(row.getPeerIdentity()).as("peer_identity").isEqualTo(WIDE_SERVICE);
    assertSecurityErrorResponse(delete, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertThat(stateOfDraft(seeded.draftId())).isEqualTo(before);
  }

  @Test
  @DisplayName("Bound token: an empty roles claim gets none of the entry's roles")
  void aBoundTokenWithNoRoleGetsNone() {
    Reply reply = list(Request.with(serviceToken(SERVICE)).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertThat(awaitOnlyRowFor(reply).getDerivedRoles()).as("derived_roles").isNullOrEmpty();
  }

  // ---- a successful write under the wildcard ---------------------------------------------------

  @Test
  @DisplayName("Bound token: a create records the new row's key; the decision line says *")
  void aBoundTokenCreatesAndTheRecordNamesTheRowsKey() {
    Reply reply =
        post(
            SPEC_BASE,
            Request.with(bound())
                .group(PLATFORM_GROUP)
                .body(GroupAuthorizationFixtures.createBody(UNBOUND_KEY)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    assertPlatformSuccessRecord(reply, UNBOUND_KEY);
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", "ALLOW")
        .containsEntry("specKey", "*");
  }

  @Test
  @DisplayName("Bound token: a change records the changed row's key")
  void aBoundTokenChangesARowAndTheRecordNamesItsKey() {
    Seeded seeded = seedDraft(UNBOUND_KEY, markerName("platform-delete"));

    Reply reply =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + seeded.draftId(),
            Request.with(bound()).group(PLATFORM_GROUP).ifMatch(seeded.draftEtag()));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(204);
    assertPlatformSuccessRecord(reply, UNBOUND_KEY);
  }

  private void assertPlatformSuccessRecord(Reply reply, String specKey) {
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .result("SUCCESS")
        .decision("ALLOW")
        .grantSource("platform")
        .group(PLATFORM_GROUP)
        .caller(SERVICE)
        .tokenRoles("devops")
        .derivedRoles("devops");
    assertThat(row.getPeerIdentity()).as("peer_identity").isEqualTo(SERVICE);
    assertThat(row.getSpecKey()).as("spec_key").isEqualTo(specKey);
  }

  // ---- an unbound token ------------------------------------------------------------------------

  @Test
  @DisplayName("Unlisted sub: a valid token of another service is 403 and names no peer")
  void anotherServiceIsNotBound() {
    Reply reply = list(Request.with(serviceToken(OTHER_SERVICE, "devops")).group(PLATFORM_GROUP));

    assertRefusedAsUnbound(reply, OTHER_SERVICE);
  }

  @Test
  @DisplayName("Unlisted sub: a platform-issued token of an ordinary caller is 403")
  void anOrdinaryCallerIsNotBound() {
    Reply reply = list(Request.with(platformIssuedToken(CALLER, "devops")).group(PLATFORM_GROUP));

    assertRefusedAsUnbound(reply, CALLER);
  }

  @Test
  @DisplayName("iss differs from sub: a listed sub from the normal decoder is 403")
  void aListedSubWithAnotherIssuerIsNotBound() {
    Reply reply = list(Request.with(platformIssuedToken(SERVICE, "devops")).group(PLATFORM_GROUP));

    assertRefusedAsUnbound(reply, SERVICE);
  }

  @ParameterizedTest(name = "a valid service token of \"{0}\" is not ic-ms")
  @ValueSource(strings = {"IC-MS", "ic-ms2"})
  @DisplayName("Exact comparison: another case or one more character is not bound")
  void theComparisonIsExact(String service) {
    Reply reply = list(Request.with(serviceToken(service, "devops")).group(PLATFORM_GROUP));

    assertRefusedAsUnbound(reply, service);
  }

  @ParameterizedTest(name = "a platform-issued token with sub \"{0}\" is not ic-ms")
  @ValueSource(strings = {"Ic-Ms", "ic-ms ", "ic-m"})
  @DisplayName("Exact comparison: a near miss of the normal decoder is not bound either")
  void aNearMissSubjectIsNotBound(String subject) {
    Reply reply = list(Request.with(platformIssuedToken(subject, "devops")).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(awaitOnlyRowFor(reply).getPeerIdentity()).isNull();
  }

  @Test
  @DisplayName("Invalid token: a service token with a wrong signature stays 401")
  void anInvalidTokenStaysUnauthorized() {
    String token =
        ServiceTestTokens.forService(SERVICE).roles(List.of("devops")).signedWithWrongKey().build();

    Reply reply = list(Request.with(token).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(401);
    assertThat(reply.header("X-Total-Count")).isNull();
  }

  // ---- the wildcard and replay -----------------------------------------------------------------

  @Test
  @DisplayName("Wildcard: an unbound token reads neither the list nor a specification")
  void anUnboundTokenGetsNothingFromTheWildcard() {
    String name = markerName("platform-unbound");
    Seeded seeded = seedDraft(UNBOUND_KEY, name);
    String token = platformIssuedToken(CALLER, "devops");

    Reply list = listByName(token, PLATFORM_GROUP, name);
    Reply read =
        get(SPEC_BASE + "/draft/" + seeded.draftId(), Request.with(token).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(list, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertSecurityErrorResponse(read, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(list.body()).doesNotContain(UNBOUND_KEY);
    assertThat(read.body()).doesNotContain(UNBOUND_KEY);
  }

  @Test
  @DisplayName("Replay: without the bound token the header value changes nothing on any route")
  void aReplayedHeaderGainsNothingWithoutTheBoundToken() {
    Seeded seeded = seedDraft(UNBOUND_KEY, markerName("platform-replay"));
    String token = platformIssuedToken(CALLER, "devops");
    long recordsBefore = recordRepository.count();
    RowState before = stateOfDraft(seeded.draftId());

    Reply create =
        post(
            SPEC_BASE,
            Request.with(token)
                .group(PLATFORM_GROUP)
                .body(GroupAuthorizationFixtures.createBody(UNBOUND_KEY)));
    Reply delete =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + seeded.draftId(),
            Request.with(token).group(PLATFORM_GROUP).ifMatch(seeded.draftEtag()));

    assertSecurityErrorResponse(create, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertSecurityErrorResponse(delete, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(recordRepository.count()).isEqualTo(recordsBefore);
    assertThat(stateOfDraft(seeded.draftId())).isEqualTo(before);
  }

  @Test
  @DisplayName("Replay: on another route the bound token gains only what the entry grants")
  void aReplayedHeaderGainsOnlyTheEntryGrantOnAnotherRoute() {
    Seeded seeded = seedDraft(KEY_OF_GROUP_ONE, markerName("platform-route"));
    String token = serviceToken(OTHER_SERVICE, "busops");

    Reply delete =
        send(
            HttpMethod.DELETE,
            SPEC_BASE + "/draft/" + seeded.draftId(),
            Request.with(token).group(LIMITED_PLATFORM_GROUP).ifMatch(seeded.draftEtag()));
    Reply create =
        post(
            SPEC_BASE,
            Request.with(token)
                .group(LIMITED_PLATFORM_GROUP)
                .body(GroupAuthorizationFixtures.createBody(KEY_OF_GROUP_TWO)));

    assertSecurityErrorResponse(delete, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    assertSecurityErrorResponse(create, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
  }
}
