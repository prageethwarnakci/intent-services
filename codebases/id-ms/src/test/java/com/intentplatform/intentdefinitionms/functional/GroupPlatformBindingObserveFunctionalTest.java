package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingFunctionalTestBase;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The platform binding under {@code observe} (issue 1774, step 4; ID MS Specification section 3.15,
 * "Modes"; ID-AC-031 observe clause, ID-AC-033, ID-AC-034 observe clause). Every decision is
 * evaluated and recorded as the decision that would have been taken, and the request then proceeds
 * exactly as it would with group checks off: nothing is refused, hidden or filtered, so the
 * wildcard grants nothing a caller would not have with the checks off.
 */
class GroupPlatformBindingObserveFunctionalTest extends PlatformBindingFunctionalTestBase {

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "observe");
  }

  private List<String> keysOf(Reply reply) {
    return StreamSupport.stream(json(reply).spliterator(), false)
        .map(node -> node.path("specKey").asText())
        .toList();
  }

  @Test
  @DisplayName("Observe: a bound platform token is recorded OBSERVE_ALLOW with its peer identity")
  void aBoundPlatformTokenIsRecordedObserveAllowWithItsPeerIdentity() {
    Reply reply = list(Request.with(boundToken()).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row).decision("OBSERVE_ALLOW").reason(null).grantSource("platform").caller(PLATFORM_PEER);
    assertThat(row.getPeerIdentity()).isEqualTo(PLATFORM_PEER);
  }

  static Stream<Arguments> unboundAssertions() {
    return Stream.of(
        Arguments.of("a sub not listed", personToken(), PERSON),
        Arguments.of("iss differs from sub", issDiffersFromSubToken(), PLATFORM_PEER),
        Arguments.of("another listed service", otherServiceToken(), OTHER_SERVICE));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unboundAssertions")
  @DisplayName("Observe: an unbound platform assertion proceeds and records OBSERVE_DENY")
  void underObserveAnUnboundPlatformAssertionProceedsAndRecordsObserveDeny(
      String description, String token, String caller) {
    String name = markerName("observe-unbound");
    seedDraft(uniqueKey("observe-unbound"), name);

    Reply reply = get(listPath(name), Request.with(token).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_");
    assertThat(keysOf(reply)).hasSize(1);
    IdMsAuditRecord row = awaitOnlyRowFor(reply);
    check(row)
        .decision("OBSERVE_DENY")
        .reason("GROUP_NOT_AUTHORIZED")
        .grantSource(null)
        .group(PLATFORM_GROUP)
        .caller(caller);
    assertThat(row.getPeerIdentity()).isNull();
    assertThat(logs.events("GroupContextFilter", Level.WARN))
        .as("a refusal is a decision, not a failure of the check")
        .isEmpty();
  }

  @Test
  @DisplayName("Observe: an extra role proceeds and records OBSERVE_DENY GROUP_ROLE_MISMATCH")
  void underObserveAnExtraRoleProceedsAndRecordsTheMismatch() {
    Reply reply = list(Request.with(boundToken(List.of("busops", "devops"))).group(PLATFORM_GROUP));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    check(awaitOnlyRowFor(reply))
        .decision("OBSERVE_DENY")
        .reason("GROUP_ROLE_MISMATCH")
        .grantSource("platform");
  }

  @Test
  @DisplayName("Observe: a platform token with no roles claim is 403 INSUFFICIENT_ROLE, as off")
  void underObserveAPlatformTokenWithNoRolesClaimIs403InsufficientRole() {
    Reply reply =
        list(Request.with(serviceTokenWithoutRolesClaim(PLATFORM_PEER)).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(reply, 403, "FORBIDDEN", "INSUFFICIENT_ROLE");
    check(awaitOnlyRowFor(reply)).decision("OBSERVE_ALLOW").grantSource("platform");
  }

  @Test
  @DisplayName("Observe: every list is unfiltered, so the wildcard grants nothing beyond off")
  void underObserveTheWildcardGrantsNothingBeyondOff() {
    String name = markerName("observe-wildcard");
    String other = uniqueKey("observe-other");
    seedDraft(other, name);
    seedDraft(ORDINARY_KEY, name);

    Reply platform = get(listPath(name), Request.with(boundToken()).group(PLATFORM_GROUP));
    Reply ordinary = get(listPath(name), Request.with(personToken()).group(ORDINARY_GROUP));

    assertThat(keysOf(platform)).containsExactlyInAnyOrder(other, ORDINARY_KEY);
    assertThat(keysOf(ordinary))
        .as("the ordinary group's list is not filtered under observe either")
        .containsExactlyInAnyOrder(other, ORDINARY_KEY);
  }
}
