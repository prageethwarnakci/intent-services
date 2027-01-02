package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The group check of a gateway call in every group mode and under either {@code
 * unconfiguredDefault}, and with a rules file that holds no entry (issue 1774, step 5; ID-AC-143;
 * ID-AC-027, the clause "every gateway call is refused"; ID MS Specification section 3.15, "Modes":
 * the mode and {@code unconfiguredDefault} apply to calls that carry a token). The filter is run on
 * its own, with the policy loaded from the rules text, so each of the six combinations of mode and
 * default is checked without starting the application; the same steps through the running
 * application are in the {@code GatewayCallGroup*FunctionalTest} classes.
 */
class GroupContextFilterGatewayCallTest {

  private static final String GATEWAY = XForwardedClientCert.GATEWAY_IDENTITY;

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private static GroupPolicy policy(String mode, String unconfiguredDefault) {
    String text =
        PlatformRulesFixture.text(mode)
            .replace(
                "unconfiguredDefault: coarse-only", "unconfiguredDefault: " + unconfiguredDefault);
    return GroupRulesLoader.load(text.getBytes(StandardCharsets.UTF_8));
  }

  private static GroupPolicy noEntries(String mode, String unconfiguredDefault) {
    String text =
        PlatformRulesFixture.noEntriesText(mode)
            .replace(
                "unconfiguredDefault: coarse-only", "unconfiguredDefault: " + unconfiguredDefault);
    return GroupRulesLoader.load(text.getBytes(StandardCharsets.UTF_8));
  }

  private static GroupContextFilter filter(GroupPolicy policy) {
    return new GroupContextFilter(
        policy,
        new PolicyGroupEntryLookup(policy),
        new EntryGroupRoleResolver(new ServiceJwtProperties("id-ms")),
        new RoleGroupAuthorityReplacer(),
        new SecurityErrorResponseWriter(new ObjectMapper()),
        mock(IdMsAuditService.class));
  }

  /** The outcome of one gateway call through the filter. */
  private record Outcome(
      GroupReason refusedWith, int status, boolean chainRan, GroupDecision decision) {}

  private static Outcome gatewayCall(GroupPolicy policy, String... groupLines) throws Exception {
    SecurityContextHolder.getContext().setAuthentication(new GatewayCallAuthentication(GATEWAY));
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/tmf-api/intentManagement/v5/probe/read");
    for (String line : groupLines) {
      request.addHeader("x-group-id", line);
    }
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();
    GroupAccessDeniedException denied =
        catchThrowableOfType(
            GroupAccessDeniedException.class,
            () -> filter(policy).doFilter(request, response, chain));
    return new Outcome(
        denied == null ? null : denied.reason(),
        response.getStatus(),
        chain.getRequest() != null,
        (GroupDecision) request.getAttribute(GroupDecision.REQUEST_ATTRIBUTE));
  }

  static Stream<Arguments> modesAndDefaults() {
    return Stream.of("off", "observe", "enforce")
        .flatMap(mode -> Stream.of(Arguments.of(mode, "coarse-only"), Arguments.of(mode, "deny")));
  }

  @ParameterizedTest(name = "mode {0}, unconfiguredDefault {1}")
  @MethodSource("modesAndDefaults")
  @DisplayName("A group with no entry is refused GROUP_NOT_AUTHORIZED whatever the default")
  void aGroupWithNoEntryIs403WhateverTheUnconfiguredDefault(String mode, String fallback)
      throws Exception {
    Outcome outcome = gatewayCall(policy(mode, fallback), "no-such-group");

    assertThat(outcome.refusedWith()).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
    assertThat(outcome.chainRan()).isFalse();
    assertThat(outcome.decision().decision()).isEqualTo("DENY");
    assertThat(outcome.decision().peerIdentity()).isEqualTo(GATEWAY);
    assertThat(outcome.decision().tokenRoles()).isNull();
  }

  @ParameterizedTest(name = "mode {0}, unconfiguredDefault {1}")
  @MethodSource("modesAndDefaults")
  @DisplayName("A platform group is refused GROUP_NOT_AUTHORIZED")
  void aPlatformGroupIs403GroupNotAuthorized(String mode, String fallback) throws Exception {
    Outcome outcome = gatewayCall(policy(mode, fallback), PlatformRulesFixture.PLATFORM_GROUP);

    assertThat(outcome.refusedWith()).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
    assertThat(outcome.chainRan()).isFalse();
    assertThat(outcome.decision().derivedRoles()).isNull();
  }

  @ParameterizedTest(name = "mode {0}, unconfiguredDefault {1}")
  @MethodSource("modesAndDefaults")
  @DisplayName("A missing header is refused GROUP_CONTEXT_REQUIRED")
  void aMissingHeaderIs403GroupContextRequired(String mode, String fallback) throws Exception {
    Outcome outcome = gatewayCall(policy(mode, fallback));

    assertThat(outcome.refusedWith()).isEqualTo(GroupReason.GROUP_CONTEXT_REQUIRED);
    assertThat(outcome.chainRan()).isFalse();
    assertThat(outcome.decision().decision()).isEqualTo("DENY");
  }

  @ParameterizedTest(name = "mode {0}, unconfiguredDefault {1}")
  @MethodSource("modesAndDefaults")
  @DisplayName("A malformed or repeated header is answered 400 by the check itself")
  void aMalformedOrRepeatedHeaderIs400(String mode, String fallback) throws Exception {
    Outcome malformed = gatewayCall(policy(mode, fallback), "-bad");
    Outcome repeated =
        gatewayCall(
            policy(mode, fallback),
            PlatformRulesFixture.ORDINARY_GROUP,
            PlatformRulesFixture.ORDINARY_GROUP);

    for (Outcome outcome : List.of(malformed, repeated)) {
      assertThat(outcome.refusedWith()).isNull();
      assertThat(outcome.status()).isEqualTo(400);
      assertThat(outcome.chainRan()).isFalse();
      assertThat(outcome.decision().reason()).isEqualTo(GroupReason.GROUP_HEADER_MALFORMED);
      assertThat(outcome.decision().decision()).isEqualTo("DENY");
    }
  }

  @ParameterizedTest(name = "mode {0}, unconfiguredDefault {1}")
  @MethodSource("modesAndDefaults")
  @DisplayName("An ordinary entry's roles become the caller's authorities; the decision is ALLOW")
  void anOrdinaryEntryGivesItsRolesAndTheDecisionIsAllow(String mode, String fallback)
      throws Exception {
    Outcome outcome = gatewayCall(policy(mode, fallback), PlatformRulesFixture.DEVOPS_GROUP);

    assertThat(outcome.refusedWith()).isNull();
    assertThat(outcome.chainRan()).isTrue();
    GroupDecision decision = outcome.decision();
    assertThat(decision.decision()).isEqualTo("ALLOW");
    assertThat(decision.reason()).isNull();
    assertThat(decision.derivedRoles()).containsExactly("devops");
    assertThat(decision.tokenRoles()).isNull();
    assertThat(decision.grantSource()).isEqualTo("group");
    assertThat(decision.peerIdentity()).isEqualTo(GATEWAY);
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    assertThat(authentication).isInstanceOf(GatewayCallAuthentication.class);
    assertThat(authentication.getAuthorities())
        .extracting(GrantedAuthority::getAuthority)
        .containsExactly("ROLE_DEVOPS");
    assertThat(authentication.getName()).isEqualTo(PlatformRulesFixture.DEVOPS_GROUP);
  }

  @ParameterizedTest(name = "mode {0}")
  @ValueSource(strings = {"off", "observe", "enforce"})
  @DisplayName("A rules file with no entries refuses every gateway call by the normal order")
  void aRulesFileWithNoEntriesRefusesEveryGatewayCall(String mode) throws Exception {
    for (String fallback : List.of("coarse-only", "deny")) {
      GroupPolicy policy = noEntries(mode, fallback);

      assertThat(gatewayCall(policy).refusedWith()).isEqualTo(GroupReason.GROUP_CONTEXT_REQUIRED);
      for (String group :
          List.of(
              PlatformRulesFixture.ORDINARY_GROUP,
              PlatformRulesFixture.PLATFORM_GROUP,
              "no-such-group")) {
        Outcome outcome = gatewayCall(policy, group);
        assertThat(outcome.refusedWith()).as(group).isEqualTo(GroupReason.GROUP_NOT_AUTHORIZED);
        assertThat(outcome.chainRan()).isFalse();
      }
    }
  }
}
