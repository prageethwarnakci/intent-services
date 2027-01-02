package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert.GATEWAY_IDENTITY;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The group steps of a gateway call, the same in every group mode (issue 1774, step 5; ID-AC-143,
 * the gateway clauses of ID-AC-032 and ID-AC-113; ID MS Specification section 3.15, "Modes",
 * "Failure responses" and "Evaluation order", section 3.18; ID-AC-122 (a) for the caller and peer
 * identity of a gateway call). A subclass starts the application in one mode, with the rules of
 * {@link PlatformRulesFixture} ({@code unconfiguredDefault: coarse-only}), the gateway identity
 * {@link XForwardedClientCert#GATEWAY_IDENTITY}, the read cache on a fake Redis, the failure
 * injection doubles and the test-only routes below {@code /tmf-api/intentManagement/v5} ({@link
 * GatewayProbe}, {@link GatewaySpecificationProbe}).
 *
 * <p>A gateway call carries no token: its roles and keys come from its group's entry only. Every
 * test here is run in each mode and asserts the same answer; the only test whose expectation
 * depends on the mode is the control of a token call, {@link #aTokenCallIsUnchangedInThisMode}. A
 * group with no entry under {@code unconfiguredDefault: deny}, and a file with no entries, are in
 * {@code GroupContextFilterGatewayCallTest}; no rules file is in {@code
 * GatewayCallNoRulesFileFunctionalTest}.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.security.gateway.identity=" + GATEWAY_IDENTITY,
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
@Import({
  GatewayProbe.Config.class,
  GatewaySpecificationProbe.Config.class,
  GroupFailureInjection.Config.class
})
public abstract class GatewayCallGroupContract extends GroupBindingFunctionalTestBase {

  public static final String ORDINARY_GROUP = PlatformRulesFixture.ORDINARY_GROUP;
  public static final String ORDINARY_KEY = PlatformRulesFixture.ORDINARY_KEY;
  public static final String DEVOPS_GROUP = PlatformRulesFixture.DEVOPS_GROUP;
  public static final String PLATFORM_GROUP = PlatformRulesFixture.PLATFORM_GROUP;

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  /** Writes the rules of {@link PlatformRulesFixture} for {@code mode} and registers their path. */
  protected static void registerRules(DynamicPropertyRegistry registry, String mode) {
    try {
      Path directory = Files.createTempDirectory("gateway-call-" + mode + "-");
      directory.toFile().deleteOnExit();
      Path file = PlatformRulesFixture.writeTo(directory, mode);
      file.toFile().deleteOnExit();
      registry.add("intent.authorization.group.rules-path", file::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  /** The mode the subclass started the application in. */
  protected abstract Mode mode();

  // ---- requests -------------------------------------------------------------------------------

  /** A gateway call: no token, one certificate header whose one element names the gateway. */
  protected static Request gateway() {
    return Request.with(null)
        .header(XForwardedClientCert.HEADER, XForwardedClientCert.oneElement(GATEWAY_IDENTITY));
  }

  /** A gateway call of {@code group}. */
  protected static Request gatewayOf(String group) {
    return gateway().group(group);
  }

  private Reply probeRead(Request request) {
    return get(GatewayProbe.READ, request);
  }

  private Reply probeWrite(Request request) {
    return post(GatewayProbe.WRITE, request);
  }

  private Reply specRead(String draftId, Request request) {
    return get(GatewaySpecificationProbe.BASE + "/draft/" + draftId, request);
  }

  private Reply specList(String name, Request request) {
    return get(GatewaySpecificationProbe.listPath(name), request);
  }

  private Reply specDeleteDraft(String draftId, Request request) {
    return send(HttpMethod.DELETE, GatewaySpecificationProbe.BASE + "/draft/" + draftId, request);
  }

  /** A create on the probe route, its body completed with the NaaS attributes a create needs. */
  private Reply specCreate(String specKey, Request request) {
    String body =
        NaasFixtures.completeCreate(
            naasFixtureJdbc, "{\"specKey\": \"" + specKey + "\", \"name\": \"Gateway Create\"}");
    return post(GatewaySpecificationProbe.BASE, request.body(body));
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  // ---- the record of a gateway call -----------------------------------------------------------

  /**
   * The fields that every record of a gateway call holds (ID-AC-122 (a); gateway-calls design brief
   * section 9): the caller identity is the group in lower case, or null when the header is missing,
   * malformed or repeated; the peer identity is the gateway identity; the token roles are null; the
   * decision never carries {@code OBSERVE_}.
   */
  private static void assertGatewayRecord(IdMsAuditRecord row, String callerIdentity) {
    assertThat(row.getCallerIdentity()).as("caller_identity").isEqualTo(callerIdentity);
    assertThat(row.getPeerIdentity()).as("peer_identity").isEqualTo(GATEWAY_IDENTITY);
    assertThat(row.getTokenRoles()).as("token_roles").isNull();
    if (row.getDecision() != null) {
      assertThat(row.getDecision()).as("decision").doesNotStartWith("OBSERVE_");
    }
  }

  // ---- the header -----------------------------------------------------------------------------

  @Test
  @DisplayName("Gateway call: a missing x-group-id is 403 GROUP_CONTEXT_REQUIRED, in every mode")
  void aMissingHeaderIs403GroupContextRequired() {
    for (Reply reply : List.of(probeRead(gateway()), probeWrite(gateway()))) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
      IdMsAuditRecord row = awaitOnlyRowFor(reply);
      check(row).result("FAILURE").decision("DENY").reason("GROUP_CONTEXT_REQUIRED").group(null);
      assertGatewayRecord(row, null);
    }
  }

  @ParameterizedTest(name = "x-group-id \"{0}\"")
  @ValueSource(strings = {"x", "-leading-hyphen", "has space", "a/b", "g1,g2"})
  @DisplayName("Gateway call: a malformed x-group-id is 400 GROUP_HEADER_MALFORMED, in every mode")
  void aMalformedHeaderIs400(String value) {
    Reply reply = probeRead(gatewayOf(value));

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).result("FAILURE").decision("DENY").reason("GROUP_HEADER_MALFORMED").group(null);
    assertGatewayRecord(row, null);
  }

  @Test
  @DisplayName("Gateway call: a repeated x-group-id is 400 GROUP_HEADER_MALFORMED, in every mode")
  void aRepeatedHeaderIs400() {
    Reply reply = probeWrite(gateway().group(ORDINARY_GROUP, ORDINARY_GROUP));

    assertSecurityErrorResponse(reply, 400, "BAD_REQUEST", "GROUP_HEADER_MALFORMED");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("DENY").reason("GROUP_HEADER_MALFORMED").group(null);
    assertGatewayRecord(row, null);
  }

  // ---- the entry ------------------------------------------------------------------------------

  @Test
  @DisplayName("Gateway call: a group with no entry is 403 GROUP_NOT_AUTHORIZED under coarse-only")
  void aGroupWithNoEntryIs403WhateverTheUnconfiguredDefault() {
    for (Reply reply :
        List.of(
            probeRead(gatewayOf(UNCONFIGURED_GROUP)),
            probeWrite(gatewayOf(UNCONFIGURED_GROUP)),
            specList("any", gatewayOf(UNCONFIGURED_GROUP)))) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
      IdMsAuditRecord row = awaitOnlyRowFor(reply);
      check(row)
          .result("FAILURE")
          .decision("DENY")
          .reason("GROUP_NOT_AUTHORIZED")
          .group(UNCONFIGURED_GROUP)
          .grantSource(null);
      assertGatewayRecord(row, UNCONFIGURED_GROUP);
    }
  }

  @Test
  @DisplayName("Gateway call: a platform group is 403 GROUP_NOT_AUTHORIZED, even with its token")
  void aPlatformGroupIs403GroupNotAuthorized() {
    Reply bare = probeRead(gatewayOf(PLATFORM_GROUP));
    // The token bound to the platform entry is in the Authorization header, which a gateway call
    // never reads.
    Reply withToken =
        specList(
            "any",
            gatewayOf(PLATFORM_GROUP)
                .header(
                    HttpHeaders.AUTHORIZATION, "Bearer " + PlatformServiceTokens.hs256().build()));

    for (Reply reply : List.of(bare, withToken)) {
      assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
      IdMsAuditRecord row = awaitOnlyRowFor(reply);
      check(row).decision("DENY").reason("GROUP_NOT_AUTHORIZED").group(PLATFORM_GROUP);
      assertGatewayRecord(row, PLATFORM_GROUP);
    }
  }

  // ---- roles ----------------------------------------------------------------------------------

  @Test
  @DisplayName("Gateway call: a role the route needs and the entry lacks is 403 INSUFFICIENT_ROLE")
  void aRoleTheEntryLacksIs403InsufficientRole() {
    Seeded own = seedDraft(ORDINARY_KEY, markerName("gw-role"));

    Reply reply = specDeleteDraft(own.draftId(), gatewayOf(ORDINARY_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    // The group check passed, so its decision is ALLOW (ID-AC-122 (h)).
    check(row)
        .result("FAILURE")
        .decision("ALLOW")
        .reason("INSUFFICIENT_ROLE")
        .group(ORDINARY_GROUP)
        .grantSource("group")
        .derivedRoles("busops");
    assertGatewayRecord(row, ORDINARY_GROUP);
    assertThat(recordRepository.findByDraftId(own.draftId())).as("the draft is kept").isPresent();
  }

  @Test
  @DisplayName("Gateway call: the entry's roles decide, never a role of any token it carries")
  void theEntrysRolesDecideNotAnyTokenRole() {
    Seeded own = seedDraft(ORDINARY_KEY, markerName("gw-token-role"));

    // A devops token in the Authorization header does not give the busops entry the delete.
    Reply busopsWithDevopsToken =
        specDeleteDraft(
            own.draftId(),
            gatewayOf(ORDINARY_GROUP).header(HttpHeaders.AUTHORIZATION, "Bearer " + devops()));
    // A busops token does not take the devops entry's role away: the delete passes the role rule
    // and meets the binding, which hides the row of a key the entry does not hold.
    Reply devopsWithBusopsToken =
        specDeleteDraft(
            own.draftId(),
            gatewayOf(DEVOPS_GROUP).header(HttpHeaders.AUTHORIZATION, "Bearer " + busops()));

    assertSecurityErrorResponse(busopsWithDevopsToken, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    IdMsAuditRecord busopsRow = awaitOnlyRowFor(busopsWithDevopsToken);
    check(busopsRow).derivedRoles("busops");
    assertGatewayRecord(busopsRow, ORDINARY_GROUP);

    assertThat(devopsWithBusopsToken.status()).as(devopsWithBusopsToken.shortBody()).isEqualTo(404);
    IdMsAuditRecord devopsRow = awaitOnlyRowFor(devopsWithBusopsToken);
    check(devopsRow).derivedRoles("devops").decision("HIDE").reason("NOT_BOUND");
    assertGatewayRecord(devopsRow, DEVOPS_GROUP);
    assertThat(recordRepository.findByDraftId(own.draftId())).as("the draft is kept").isPresent();
  }

  // ---- specification keys ---------------------------------------------------------------------

  @Test
  @DisplayName("Gateway call: a create of a key the entry does not hold is 403 and creates nothing")
  void aCreateOfAKeyTheEntryDoesNotHoldIs403AndCreatesNothing() {
    String foreign = uniqueKey("gw-foreign");

    Reply reply = specCreate(foreign, gatewayOf(ORDINARY_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    assertThat(recordRepository.findAll())
        .as("no row of %s", foreign)
        .noneMatch(row -> foreign.equals(row.getSpecKey()));
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).result("FAILURE").decision("DENY").reason("GROUP_NOT_AUTHORIZED");
    assertThat(row.getSpecKey()).isEqualTo(foreign);
    assertGatewayRecord(row, ORDINARY_GROUP);
  }

  @Test
  @DisplayName("Gateway call: a create of the entry's key is 201, recorded with the gateway caller")
  void aCreateOfTheEntrysKeyIs201() {
    Reply reply = specCreate(ORDINARY_KEY, gatewayOf(ORDINARY_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(201);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).result("SUCCESS").decision("ALLOW").group(ORDINARY_GROUP).derivedRoles("busops");
    assertGatewayRecord(row, ORDINARY_GROUP);
  }

  @Test
  @DisplayName("Gateway call: a row of another key is 404 NOT_BOUND; a row of its key is served")
  void aHiddenRowIs404AndARowOfTheEntrysKeyIsServed() {
    Seeded hidden = seedDraft(uniqueKey("gw-hidden"), markerName("gw-hidden"));
    Seeded own = seedDraft(ORDINARY_KEY, markerName("gw-own"));

    Reply hiddenReply = specRead(hidden.draftId(), gatewayOf(ORDINARY_GROUP));
    Reply ownReply = specRead(own.draftId(), gatewayOf(ORDINARY_GROUP));

    assertThat(hiddenReply.status()).as(hiddenReply.shortBody()).isEqualTo(404);
    IdMsAuditRecord hiddenRow = awaitOnlyRowFor(hiddenReply);
    check(hiddenRow).decision("HIDE").reason("NOT_BOUND");
    assertThat(hiddenRow.getSpecKey()).isEqualTo(hidden.specKey());
    assertGatewayRecord(hiddenRow, ORDINARY_GROUP);

    assertThat(ownReply.status()).as(ownReply.shortBody()).isEqualTo(200);
    assertThat(json(ownReply).path("specKey").asText()).isEqualTo(ORDINARY_KEY);
    IdMsAuditRecord ownRow = awaitOnlyRowFor(ownReply);
    check(ownRow).result("SUCCESS").decision("ALLOW");
    assertThat(ownRow.getSpecKey()).isEqualTo(ORDINARY_KEY);
    assertGatewayRecord(ownRow, ORDINARY_GROUP);
  }

  @Test
  @DisplayName("Gateway call: a write on a row of another key is 404 before the If-Match check")
  void aWriteOnAHiddenRowIs404BeforeTheIfMatchCheck() {
    Seeded hidden = seedDraft(ORDINARY_KEY, markerName("gw-hidden-write"));

    // The devops entry holds no key: the delete passes the role rule and the row is hidden.
    Reply reply = specDeleteDraft(hidden.draftId(), gatewayOf(DEVOPS_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    check(awaitOnlyRowFor(reply)).decision("HIDE").reason("NOT_BOUND");
    assertThat(recordRepository.findByDraftId(hidden.draftId())).isPresent();
  }

  @Test
  @DisplayName("Gateway call: a list shows only the entry's keys, with counts over the visible set")
  void aListIsFilteredToTheGroupsKeys() {
    String name = markerName("gw-list");
    seedDraft(ORDINARY_KEY, name);
    seedDraft(ORDINARY_KEY, name);
    seedDraft(uniqueKey("gw-list-other"), name);

    Reply reply = specList(name, gatewayOf(ORDINARY_GROUP));
    Reply devopsReply = specList(name, gatewayOf(DEVOPS_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(keysOf(reply)).hasSize(2).containsOnly(ORDINARY_KEY);
    assertThat(reply.header("X-Total-Count")).isEqualTo("2");
    assertThat(reply.header("X-Result-Count")).isEqualTo("2");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).result("SUCCESS").decision("ALLOW").group(ORDINARY_GROUP);
    assertGatewayRecord(row, ORDINARY_GROUP);

    assertThat(devopsReply.status()).as(devopsReply.shortBody()).isEqualTo(200);
    assertThat(keysOf(devopsReply)).as("an entry with no key sees nothing").isEmpty();
    assertThat(devopsReply.header("X-Total-Count")).isEqualTo("0");
  }

  // ---- the shared cache -----------------------------------------------------------------------

  @Test
  @DisplayName("Gateway call: a list is served from the source and the shared cache holds nothing")
  void aListIsServedFromTheSourceAndTheSharedCacheHoldsNothing() {
    String name = markerName("gw-cache");
    seedDraft(ORDINARY_KEY, name);

    Reply first = specList(name, gatewayOf(ORDINARY_GROUP));
    seedDraft(ORDINARY_KEY, name);
    Reply second = specList(name, gatewayOf(ORDINARY_GROUP));

    assertThat(first.status()).isEqualTo(200);
    assertThat(keysOf(first)).hasSize(1);
    assertThat(keysOf(second))
        .as("the second list sees the row created after the first: it is not a cached copy")
        .hasSize(2);
    assertThat(listCacheKeys()).as("the list cache holds nothing").isEmpty();

    // Control: the cache is in use in this application; a token list on the private API enters it
    // except under enforce, where a list checked for a group never does (ID-AC-029).
    Reply tokenList = get(listPath(name), Request.with(busops()).group(ORDINARY_GROUP));
    assertThat(tokenList.status()).as(tokenList.shortBody()).isEqualTo(200);
    if (mode() == Mode.ENFORCE) {
      assertThat(listCacheKeys()).isEmpty();
    } else {
      assertThat(listCacheKeys()).as("a token list enters the cache as before").isNotEmpty();
    }
  }

  /** The private API's list of the rows named {@code name}. */
  private static String listPath(String name) {
    return SPEC_BASE + "?offset=0&limit=20&name=" + name;
  }

  // ---- the audit record -----------------------------------------------------------------------

  @Test
  @DisplayName("Gateway call: one record per request, ALLOW, HIDE or DENY, never an OBSERVE_ one")
  void oneRecordWithDecisionAllowHideOrDenyNeverObserve() {
    Seeded hidden = seedDraft(uniqueKey("gw-one-record"), markerName("gw-one-record"));

    Reply allow = probeRead(gatewayOf(ORDINARY_GROUP));
    Reply hide = specRead(hidden.draftId(), gatewayOf(ORDINARY_GROUP));
    Reply deny = probeRead(gatewayOf(UNCONFIGURED_GROUP));

    assertThat(allow.status()).isEqualTo(200);
    assertThat(hide.status()).isEqualTo(404);
    assertThat(deny.status()).isEqualTo(403);
    assertThat(awaitOnlyRowFor(allow).getDecision()).isEqualTo("ALLOW");
    assertThat(awaitOnlyRowFor(hide).getDecision()).isEqualTo("HIDE");
    assertThat(awaitOnlyRowFor(deny).getDecision()).isEqualTo("DENY");
    for (Reply reply : List.of(allow, hide, deny)) {
      assertThat(awaitDecisionPairs(reply).get("decision")).doesNotStartWith("OBSERVE_");
    }
  }

  @Test
  @DisplayName("Gateway call: a read writes its record in every mode, off included")
  void aReadWritesARecordInEveryModeOffIncluded() {
    Reply reply = probeRead(gatewayOf(ORDINARY_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).isEqualTo("{\"probe\":\"read\"}");
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .result("SUCCESS")
        .decision("ALLOW")
        .reason(null)
        .group(ORDINARY_GROUP)
        .grantSource("group")
        .derivedRoles("busops");
    assertGatewayRecord(row, ORDINARY_GROUP);
  }

  @Test
  @DisplayName("Gateway call: the caller identity is the group id in lower case")
  void theCallerIdentityIsTheGroupInLowerCase() {
    Reply reply = probeWrite(gatewayOf(ORDINARY_GROUP.toUpperCase(java.util.Locale.ROOT)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).group(ORDINARY_GROUP.toUpperCase(java.util.Locale.ROOT)).decision("ALLOW");
    assertGatewayRecord(row, ORDINARY_GROUP);
  }

  // ---- an unexpected failure ------------------------------------------------------------------

  @ParameterizedTest(name = "a failure in the {0}")
  @EnumSource(
      value = Stage.class,
      names = {"HEADER", "POLICY_LOOKUP", "ROLE_RESOLUTION"})
  @DisplayName("Gateway call: an unexpected failure inside the group check is the generic 500")
  void anUnexpectedFailureInsideTheCheckIsTheGeneric500(Stage stage) {
    GroupFailureInjection.arm(stage);

    Reply read = probeRead(gatewayOf(ORDINARY_GROUP));
    Reply write = probeWrite(gatewayOf(ORDINARY_GROUP));

    for (Reply reply : List.of(read, write)) {
      assertSecurityErrorResponse(reply, 500, "INTERNAL_ERROR", "UNEXPECTED_ERROR");
      assertThat(reply.body()).doesNotContain("probe").doesNotContain("injected");
      IdMsAuditRecord row = awaitOnlyRowFor(reply);
      // The check failed, so the record has no decision (ID-AC-122 (i)).
      check(row).result("FAILURE").reason("UNEXPECTED_ERROR").decision(null);
      assertThat(row.getPeerIdentity()).isEqualTo(GATEWAY_IDENTITY);
    }
    assertThat(GroupFailureInjection.reached(stage))
        .as("the %s stage is on the request path", stage)
        .isPositive();
  }

  @Test
  @DisplayName("Gateway call: an unexpected failure of the binding is the generic 500")
  void anUnexpectedFailureOfTheBindingIsTheGeneric500() {
    GroupFailureInjection.arm(Stage.BINDING);

    Reply reply = specList("any", gatewayOf(ORDINARY_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(500);
    assertThat(json(reply).path("reason").asText()).isEqualTo("UNEXPECTED_ERROR");
    assertThat(reply.header("X-Total-Count")).as("no list was served").isNull();
    assertThat(GroupFailureInjection.reached(Stage.BINDING)).isPositive();
  }

  // ---- control: a token call ------------------------------------------------------------------

  @Test
  @DisplayName("Control: a token call on the same route keeps the rules of the mode")
  void aTokenCallIsUnchangedInThisMode() {
    Reply noHeader = probeRead(Request.with(busops()));
    Reply unconfigured = probeRead(Request.with(busops()).group(UNCONFIGURED_GROUP));

    switch (mode()) {
      case OFF -> {
        assertThat(noHeader.status()).as(noHeader.shortBody()).isEqualTo(200);
        assertThat(unconfigured.status()).isEqualTo(200);
        assertThat(rowsFor(noHeader.correlationId())).as("off: a read writes none").isEmpty();
        assertThat(rowsFor(unconfigured.correlationId())).isEmpty();
      }
      case OBSERVE -> {
        assertThat(noHeader.status()).as(noHeader.shortBody()).isEqualTo(200);
        assertThat(unconfigured.status()).isEqualTo(200);
        IdMsAuditRecord row = awaitOnlyRowFor(noHeader);
        check(row).decision("OBSERVE_DENY").reason("GROUP_CONTEXT_REQUIRED").caller(CALLER);
        assertThat(row.getPeerIdentity()).isNull();
        check(awaitOnlyRowFor(unconfigured)).decision("OBSERVE_ALLOW").grantSource("coarse-only");
      }
      case ENFORCE -> {
        assertSecurityErrorResponse(noHeader, 403, "FORBIDDEN", "GROUP_CONTEXT_REQUIRED");
        assertThat(unconfigured.status()).as("coarse-only serves it").isEqualTo(200);
        check(awaitOnlyRowFor(unconfigured)).decision("ALLOW").grantSource("coarse-only");
      }
    }
  }
}
