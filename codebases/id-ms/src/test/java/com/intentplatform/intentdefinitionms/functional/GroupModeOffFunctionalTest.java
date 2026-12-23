package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationStatus;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.functional.support.GroupOffFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Mode {@code off} (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, task 2.3;
 * capability {@code id-ms-group-context-filter}, requirement "One mode rule", scenario "Off ignores
 * the header"; capability {@code id-ms-group-audit}, scenarios "Group mode off" and "Outside the
 * check"; ADR-021 11.5). The application runs with the {@code roles-off} rules: the file is valid
 * and loaded, the filter is built, and nothing is checked.
 *
 * <p>Under {@code off} the header is not read, no entry is resolved, no group audit record is
 * written and the token's roles decide as before, so every case here is also what the code answered
 * before the filter existed, except that the status reports the filter registered. The probes, the
 * error dispatch and the unchanged paths are in {@link GroupModeIndependentOffFunctionalTest}.
 */
class GroupModeOffFunctionalTest extends GroupOffFunctionalTestBase {

  private static final String CALLER = "off-mode-caller";

  @Autowired private GroupAuthorizationStatus status;

  private String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  private String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  static Stream<Arguments> headersOfEveryKind() {
    return Stream.of(
        Arguments.of("no header", List.of()),
        Arguments.of("a valid header of a configured group", List.of("g1")),
        Arguments.of("a valid header of an unknown group", List.of("no-such-group")),
        Arguments.of("a malformed header", List.of("not valid!")),
        Arguments.of("a one-character header", List.of("a")),
        Arguments.of("a repeated header", List.of("g1", "g2")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("headersOfEveryKind")
  @DisplayName(
      "Off: the header is ignored, the request is answered as before, no record is written")
  void theHeaderIsIgnored(String name, List<String> lines) {
    Reply reply = list(Request.with(busops()).group(lines.toArray(String[]::new)));

    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    assertThat(reply.body()).doesNotContain("GROUP_");
    assertThat(rowsFor(reply.correlationId())).as("no group record under off").isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("headersOfEveryKind")
  @DisplayName("Off: the token's roles decide, whatever the header says about the group")
  void theTokensRolesDecide(String name, List<String> lines) {
    // g2 holds devops in the rules, but the token holds busops only: under off the token decides.
    Reply allowedByToken =
        post(
            SPEC_BASE + "/hub",
            Request.with(busops()).group(lines.toArray(String[]::new)).body("{}"));
    Reply noRoles =
        list(
            Request.with(GroupTestTokens.withEmptyRoles(CALLER))
                .group(lines.toArray(String[]::new)));

    // busops may not use a hub route, whatever a group would grant.
    assertThat(allowedByToken.status()).isEqualTo(403);
    assertThat(json(allowedByToken).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
    // A token with no roles has no authority: the entry's roles are not applied under off.
    assertThat(noRoles.status()).isEqualTo(403);
    assertThat(json(noRoles).path("reason").asText()).isEqualTo("INSUFFICIENT_ROLE");
  }

  @Test
  @DisplayName("Off: a refused request leaves its existing failure row with the seven columns null")
  void aRefusalKeepsItsExistingRowWithTheGroupColumnsNull() {
    Reply reply = list(Request.with(GroupTestTokens.withEmptyRoles(CALLER)).group("g2"));

    assertThat(reply.status()).isEqualTo(403);
    IdMsAuditRecord row = onlyRowFor(reply);
    check(row).result("FAILURE").reason("INSUFFICIENT_ROLE").caller(CALLER);
    assertSevenGroupColumnsNull(row);
  }

  @Test
  @DisplayName("Off: a successful state change leaves its record as before, the seven columns null")
  void aSuccessfulStateChangeKeepsItsRecordAsBefore() {
    String key = uniqueKey("off-create");

    Reply created = createDraftAs(devops(), "g2", key);

    assertThat(created.status()).isEqualTo(201);
    IdMsAuditRecord row = onlyRowFor(created);
    check(row)
        .operation("CREATE_SPECIFICATION")
        .result("SUCCESS")
        .reason("SPECIFICATION_CREATED")
        .caller(CALLER);
    assertThat(row.getSpecKey()).isEqualTo(key);
    assertSevenGroupColumnsNull(row);
  }

  @Test
  @DisplayName("Off: the filter is built, so the status reports it registered and the rules loaded")
  void theStatusReportsTheFilterRegisteredInOff() {
    assertThat(status.filterRegistered()).isTrue();
    assertThat(status.rulesLoaded()).isTrue();
    assertThat(status.mode()).isEqualTo(Mode.OFF);
    assertThat(status.policyVersion()).isEqualTo(FIXTURE.sha256());
  }

  private static void assertSevenGroupColumnsNull(IdMsAuditRecord row) {
    assertThat(row.getGroupId()).isNull();
    assertThat(row.getDerivedRoles()).isNull();
    assertThat(row.getTokenRoles()).isNull();
    assertThat(row.getPeerIdentity()).isNull();
    assertThat(row.getDecision()).isNull();
    assertThat(row.getGrantSource()).isNull();
    assertThat(row.getPolicyVersion()).isNull();
  }
}
