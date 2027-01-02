package com.intentplatform.intentdefinitionms.functional;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.GroupChainProbe;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * The authentication that the servlet sees under {@code enforce} (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, point 5; capability
 * {@code id-ms-group-context-filter}, requirement "Roles come from the group's entry under
 * enforce"; ADR-021 11.1 step 5 and 11.6). For a group with no entry the unconfigured default is
 * {@code coarse-only}: the token's own authorities stand, so the authentication must be exactly the
 * one the token converter built, not one rebuilt from the role names. A rebuild from the
 * lower-cased names is lossy for a name whose upper-case form does not survive the round trip, and
 * it would drop any authority that is not a {@code ROLE_*} (Spring Security adds a {@code
 * FACTOR_BEARER} authority to the authentication of a bearer token). In every case the principal
 * name and the audit caller identity stay the token's {@code sub}.
 *
 * <p>A {@link GroupChainProbe} after the security chain keeps the authentication that the servlet
 * would read from the security context.
 */
@Import(GroupChainProbe.Config.class)
class GroupCoarseOnlyAuthenticationEnforceFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String SUBJECT = "coarse-only-subject-7731";

  /**
   * The capital I with a dot above (U+0130): its upper-case form is itself, but its lower-case form
   * is an {@code i} and a combining dot, whose upper-case form is an {@code I} and the dot, a
   * different string. The name does not survive a trip through lower case and back.
   */
  private static final String ROUND_TRIP_LOSSY_ROLE = "\u0130x";

  @Autowired private JwtDecoder jwtDecoder;
  @Autowired private JwtAuthenticationConverter converter;

  private static Set<String> authorityNames(Authentication authentication) {
    return authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .collect(Collectors.toSet());
  }

  private Reply capturedList(String token, String group) {
    return list(Request.with(token).group(group).header(GroupChainProbe.CAPTURE_HEADER, "capture"));
  }

  @Test
  @DisplayName("Coarse-only: the servlet sees the authentication the token converter built")
  void theServletSeesTheAuthenticationTheConverterBuilt() {
    String token = GroupTestTokens.withRoles(List.of("busops", ROUND_TRIP_LOSSY_ROLE), SUBJECT);
    Authentication original = converter.convert(jwtDecoder.decode(token));

    Reply reply = capturedList(token, UNCONFIGURED_GROUP);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    Authentication seen = GroupChainProbe.capturedFor(reply.correlationId());
    assertThat(seen).as("the probe captured the authentication").isNotNull();
    assertThat(authorityNames(original))
        .as("the control: the converter keeps the lossy name as it is")
        .contains("ROLE_BUSOPS", "ROLE_\u0130X");
    assertThat(authorityNames(original))
        .as("the control: the converter's authentication also holds an authority that is no role")
        .anyMatch(authority -> !authority.startsWith("ROLE_"));
    assertThat(authorityNames(seen))
        .as("the authorities the servlet sees")
        .isEqualTo(authorityNames(original));
    assertThat(seen).isInstanceOf(JwtAuthenticationToken.class);
    assertThat(((JwtAuthenticationToken) seen).getToken().getTokenValue()).isEqualTo(token);
    assertThat(seen.getName()).isEqualTo(SUBJECT);
  }

  @Test
  @DisplayName("Coarse-only: the audit caller identity is the token subject")
  void theAuditCallerIdentityIsTheTokenSubject() {
    String token = GroupTestTokens.withRoles(List.of("busops", ROUND_TRIP_LOSSY_ROLE), SUBJECT);

    Reply reply = capturedList(token, UNCONFIGURED_GROUP);

    IdMsAuditRecord row = onlyRowFor(reply);
    check(row).grantSource("coarse-only").caller(SUBJECT).decision("ALLOW");
  }

  @Test
  @DisplayName("Group entry: the servlet sees the entry's roles, with the token and subject kept")
  void theServletSeesTheEntrysRolesWithTheTokenAndSubjectKept() {
    // The control for the tests above: the probe does see a replaced authentication, so the
    // coarse-only result is not an artefact of where the probe sits.
    String token = GroupTestTokens.withEmptyRoles(SUBJECT);

    Reply reply = capturedList(token, GROUP_ONE);

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    Authentication seen = GroupChainProbe.capturedFor(reply.correlationId());
    assertThat(seen).isNotNull();
    assertThat(authorityNames(seen)).containsExactly("ROLE_BUSOPS");
    assertThat(seen).isInstanceOf(JwtAuthenticationToken.class);
    assertThat(((JwtAuthenticationToken) seen).getToken().getTokenValue()).isEqualTo(token);
    assertThat(seen.getName()).isEqualTo(SUBJECT);
    check(onlyRowFor(reply)).grantSource("group").caller(SUBJECT);
  }
}
