package com.intentplatform.intentdefinitionms.authorization;

import static com.intentplatform.intentdefinitionms.authorization.GroupRulesFixtures.sha256Hex;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * An enforce file in the real application (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.19; it replaces the phase 1 expectations of
 * the change {@code id-ms-group-authorization-phase-1-file-and-chart}, spec "The start-up log says
 * no group check runs yet", scenario "Mode enforce in this build", under which every request was
 * "answered as before"). The application is started with a rules file that says {@code mode:
 * enforce} and {@code unconfiguredDefault: deny}, holding one group, {@code only-hubs}, with the
 * role {@code hubops}. The group-context filter now exists, so the file is no longer loaded and
 * ignored: a request with no header, a malformed header, an unknown group or a token that claims a
 * role outside the entry is refused with the typed reason, while a request with no token is still
 * {@code 401} and the probes are served as before.
 */
class GroupAuthorizationEnforceFileFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";

  private static final byte[] RULES =
      ("mode: enforce\nunconfiguredDefault: deny\ngroups:\n  only-hubs:\n    roles: [hubops]\n")
          .getBytes(java.nio.charset.StandardCharsets.UTF_8);

  private static final Path RULES_FILE = writeRules();

  @Autowired private GroupPolicy policy;
  @Autowired private MeterRegistry meterRegistry;

  private static Path writeRules() {
    try {
      Path file = Files.createTempFile("group-rules-enforce-", ".yaml");
      file.toFile().deleteOnExit();
      return Files.write(file, RULES);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registry.add("intent.authorization.group.rules-path", RULES_FILE::toString);
  }

  private HttpEntity<Void> authorised(String groupId) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.busopsToken());
    if (groupId != null) {
      headers.add("x-group-id", groupId);
    }
    return new HttpEntity<>(headers);
  }

  @Test
  @DisplayName("Enforce file: the application loads it and reports its hash")
  void theApplicationLoadsTheFileAndReportsItsHash() {
    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
    assertThat(policy.policyVersion()).isEqualTo(sha256Hex(RULES));
    assertThat(
            meterRegistry
                .find("id_ms_group_authorization_policy_info")
                .tag("hash", sha256Hex(RULES))
                .gauge())
        .isNotNull();
  }

  private ResponseEntity<String> listWith(String groupId) {
    return restTemplate.exchange(
        url(SPEC_BASE + "?offset=0&limit=20"), HttpMethod.GET, authorised(groupId), String.class);
  }

  @Test
  @DisplayName("Enforce file: a request with no x-group-id is 403 GROUP_CONTEXT_REQUIRED")
  void aRequestWithNoGroupHeaderIsRefused() {
    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);

    ResponseEntity<String> response = listWith(null);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody())
        .contains("\"code\":\"FORBIDDEN\"")
        .contains("\"reason\":\"GROUP_CONTEXT_REQUIRED\"");
  }

  @ParameterizedTest(name = "x-group-id [{0}] is {1} {2}")
  @CsvSource({
    "unknown-group, 403, GROUP_NOT_AUTHORIZED",
    "ONLY-HUBS, 403, GROUP_ROLE_MISMATCH",
    "only-hubs, 403, GROUP_ROLE_MISMATCH",
    "not a valid group id!, 400, GROUP_HEADER_MALFORMED"
  })
  @DisplayName(
      "Enforce file: each x-group-id value is answered with its typed reason, for a busops token")
  void eachGroupHeaderValueIsAnsweredWithItsTypedReason(String groupId, int status, String reason) {
    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);

    ResponseEntity<String> response = listWith(groupId);

    assertThat(response.getStatusCode().value()).isEqualTo(status);
    assertThat(response.getBody()).contains("\"reason\":\"" + reason + "\"");
  }

  @Test
  @DisplayName("Enforce file: the configured group's own roles decide, so hubops cannot list")
  void theConfiguredGroupsOwnRolesDecide() {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.hubopsToken());
    headers.add("x-group-id", "only-hubs");

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=0&limit=20"),
            HttpMethod.GET,
            new HttpEntity<>(headers),
            String.class);

    // The token claims hubops, which the entry holds, so it is no mismatch; hubops cannot list.
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody()).contains("\"reason\":\"INSUFFICIENT_ROLE\"");
  }

  @Test
  @DisplayName("Enforce file: a request with no token is still 401, whatever the header")
  void aRequestWithNoTokenIsStill401() {
    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);
    HttpHeaders headers = new HttpHeaders();
    headers.add("x-group-id", "only-hubs");

    ResponseEntity<String> response =
        restTemplate.exchange(
            url(SPEC_BASE + "?offset=0&limit=20"),
            HttpMethod.GET,
            new HttpEntity<>(headers),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @Test
  @DisplayName("Enforce file: health and readiness are served as before with no header")
  void healthAndReadinessAreServedAsBefore() {
    assertThat(policy.mode()).isEqualTo(Mode.ENFORCE);

    assertThat(
            restTemplate
                .exchange(url("/health"), HttpMethod.GET, HttpEntity.EMPTY, String.class)
                .getStatusCode())
        .isEqualTo(HttpStatus.OK);
    assertThat(
            restTemplate
                .exchange(url("/ready"), HttpMethod.GET, HttpEntity.EMPTY, String.class)
                .getStatusCode())
        .isEqualTo(HttpStatus.OK);
  }
}
