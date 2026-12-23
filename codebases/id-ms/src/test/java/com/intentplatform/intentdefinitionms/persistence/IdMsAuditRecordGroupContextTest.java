package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The bounds of the group fields on the audit record (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.13; capability {@code id-ms-group-audit},
 * requirement "The audit table gains seven nullable columns and nothing else changes"). They hold
 * without a request or a filter: {@code group_id} takes a value only when it matches the header
 * syntax and is {@code null} otherwise, never the raw value; the two role strings are the
 * comma-joined role names cut at the column length of 256.
 *
 * <p>The cases that need a real request through the filter (a malformed or repeated header, an
 * over-long roles claim in a token) are in the next test batch.
 */
class IdMsAuditRecordGroupContextTest {

  private static final int ROLES_COLUMN_LENGTH = 256;

  private static IdMsAuditRecord record() {
    return new IdMsAuditRecord(
        "ACTIVATE_SPECIFICATION",
        "ispec-1",
        "hospital-slice",
        "1.0.0",
        "DRAFT",
        "ACTIVE",
        "corr-1",
        "caller-1",
        "SUCCESS",
        "SPECIFICATION_ACTIVATED");
  }

  private static IdMsAuditRecord withGroupId(String receivedGroupId) {
    IdMsAuditRecord record = record();
    record.recordGroupDecision(
        receivedGroupId, List.of("busops"), List.of("busops"), null, "ALLOW", "group", "hash-1");
    return record;
  }

  private static IdMsAuditRecord withRoles(List<String> derived, List<String> token) {
    IdMsAuditRecord record = record();
    record.recordGroupDecision("g1", derived, token, null, "ALLOW", "group", "hash-1");
    return record;
  }

  private static List<String> roleNames(int count) {
    List<String> roles = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      roles.add("role-%04d".formatted(i));
    }
    return roles;
  }

  // ---- a record that carries no group decision -------------------------------------------------

  @Test
  @DisplayName("Group fields: a record built as before has all seven group fields null")
  void aRecordBuiltAsBeforeHasTheSevenGroupFieldsNull() {
    IdMsAuditRecord record = record();

    assertThat(record.getGroupId()).isNull();
    assertThat(record.getDerivedRoles()).isNull();
    assertThat(record.getTokenRoles()).isNull();
    assertThat(record.getPeerIdentity()).isNull();
    assertThat(record.getDecision()).isNull();
    assertThat(record.getGrantSource()).isNull();
    assertThat(record.getPolicyVersion()).isNull();
    assertThat(record.getOperation()).isEqualTo("ACTIVATE_SPECIFICATION");
    assertThat(record.getResult()).isEqualTo("SUCCESS");
    assertThat(record.getReasonCode()).isEqualTo("SPECIFICATION_ACTIVATED");
  }

  @Test
  @DisplayName("Group fields: a group decision fills the seven fields and leaves the rest alone")
  void aGroupDecisionFillsTheSevenFieldsAndLeavesTheRestAlone() {
    IdMsAuditRecord record = record();

    record.recordGroupDecision(
        "g1",
        List.of("busops"),
        List.of("busops", "devops"),
        "ic-ms",
        "OBSERVE_DENY",
        "platform",
        "0123abcd");

    assertThat(record.getGroupId()).isEqualTo("g1");
    assertThat(record.getDerivedRoles()).isEqualTo("busops");
    assertThat(record.getTokenRoles()).isEqualTo("busops,devops");
    assertThat(record.getPeerIdentity()).isEqualTo("ic-ms");
    assertThat(record.getDecision()).isEqualTo("OBSERVE_DENY");
    assertThat(record.getGrantSource()).isEqualTo("platform");
    assertThat(record.getPolicyVersion()).isEqualTo("0123abcd");
    assertThat(record.getOperation()).isEqualTo("ACTIVATE_SPECIFICATION");
    assertThat(record.getResourceId()).isEqualTo("ispec-1");
    assertThat(record.getSpecKey()).isEqualTo("hospital-slice");
    assertThat(record.getCallerIdentity()).isEqualTo("caller-1");
    assertThat(record.getResult()).isEqualTo("SUCCESS");
    assertThat(record.getReasonCode()).isEqualTo("SPECIFICATION_ACTIVATED");
  }

  // ---- group_id: only a value that matches the header syntax -----------------------------------

  @ParameterizedTest(name = "stored as received [{0}]")
  @ValueSource(
      strings = {
        "g1",
        "ab",
        "a.b_c-d",
        "0group",
        "Mixed-Case-Group",
        "UPPER",
        "group.with.dots_and-dashes"
      })
  @DisplayName("group_id: a value that matches the header syntax is stored as received")
  void aMatchingGroupIdIsStoredAsReceived(String received) {
    assertThat(withGroupId(received).getGroupId()).isEqualTo(received);
  }

  @Test
  @DisplayName("group_id: the boundaries are 2 and 128 characters")
  void theBoundariesAreTwoAndOneHundredTwentyEightCharacters() {
    String shortest = "a1";
    String longest = "a" + "b".repeat(127);
    String longestUpper = "A" + "B".repeat(127);

    assertThat(withGroupId(shortest).getGroupId()).isEqualTo(shortest);
    assertThat(withGroupId(longest).getGroupId()).hasSize(128).isEqualTo(longest);
    assertThat(withGroupId(longestUpper).getGroupId()).isEqualTo(longestUpper);

    assertThat(withGroupId("a").getGroupId()).isNull();
    assertThat(withGroupId("a" + "b".repeat(128)).getGroupId()).isNull();
    assertThat(withGroupId("A" + "B".repeat(128)).getGroupId()).isNull();
  }

  @ParameterizedTest(name = "stored as null, case {index}")
  @ValueSource(
      strings = {
        ".starts-with-dot",
        "-starts-with-dash",
        "_starts-with-underscore",
        "has space",
        " leading-space",
        "trailing-space ",
        "g1, g2",
        "g1,g2",
        "g1;g2",
        "tab\tinside",
        "line\nbreak",
        "carriage\rreturn",
        "nul\u0000byte",
        "slash/inside",
        "colon:inside",
        "at@sign",
        "gr\u00FCp",
        "\u30B0\u30EB\u30FC\u30D7",
        "emoji-😀"
      })
  @DisplayName("group_id: a value that does not match the header syntax is stored as null")
  void aNonMatchingGroupIdIsStoredAsNull(String received) {
    assertThat(withGroupId(received).getGroupId()).isNull();
  }

  @Test
  @DisplayName("group_id: the syntax check does not depend on the default locale")
  void theSyntaxCheckDoesNotDependOnTheDefaultLocale() {
    Locale previous = Locale.getDefault();
    try {
      // In a Turkish locale an upper-case I lower-cases to a dotless i, which is not a letter a-z.
      Locale.setDefault(Locale.forLanguageTag("tr-TR"));

      assertThat(withGroupId("GROUP-IDENTITY").getGroupId()).isEqualTo("GROUP-IDENTITY");
    } finally {
      Locale.setDefault(previous);
    }
  }

  @ParameterizedTest(name = "stored as null [{0}]")
  @NullAndEmptySource
  @ValueSource(strings = {" ", "   "})
  @DisplayName("group_id: a missing, empty or blank value is stored as null")
  void aMissingGroupIdIsStoredAsNull(String received) {
    assertThat(withGroupId(received).getGroupId()).isNull();
  }

  @Test
  @DisplayName("group_id: a malformed value never reaches any field of the record")
  void aMalformedValueNeverReachesAnyField() {
    String raw = "evil value, with <markup> and a comma";

    IdMsAuditRecord record = withGroupId(raw);

    assertThat(record.getGroupId()).isNull();
    String everything =
        Stream.of(
                record.getDerivedRoles(),
                record.getTokenRoles(),
                record.getPeerIdentity(),
                record.getDecision(),
                record.getGrantSource(),
                record.getPolicyVersion(),
                record.getReasonCode(),
                record.getCallerIdentity(),
                record.getResourceId())
            .map(String::valueOf)
            .collect(Collectors.joining("|"));
    assertThat(everything).doesNotContain("evil").doesNotContain("markup");
  }

  // ---- the two role strings: comma-joined and cut at 256 ---------------------------------------

  @Test
  @DisplayName("roles: they are the role names joined by a comma, in the order given")
  void rolesAreJoinedByACommaInTheOrderGiven() {
    IdMsAuditRecord record = withRoles(List.of("devops", "busops"), List.of("hubops"));

    assertThat(record.getDerivedRoles()).isEqualTo("devops,busops");
    assertThat(record.getTokenRoles()).isEqualTo("hubops");
  }

  @Test
  @DisplayName("roles: a string of exactly 256 characters is stored whole")
  void aRolesStringOfExactlyTheColumnLengthIsStoredWhole() {
    // 24 names of 9 characters and 23 commas make 239; a last name of 16 lands on 256.
    List<String> roles = new ArrayList<>(roleNames(24));
    roles.add("r".repeat(ROLES_COLUMN_LENGTH - String.join(",", roles).length() - 1));
    String joined = String.join(",", roles);
    assertThat(joined).hasSize(ROLES_COLUMN_LENGTH);

    IdMsAuditRecord record = withRoles(roles, roles);

    assertThat(record.getDerivedRoles()).isEqualTo(joined);
    assertThat(record.getTokenRoles()).isEqualTo(joined);
  }

  @Test
  @DisplayName("roles: a string one character over is cut at 256, never the raw value")
  void aRolesStringOneCharacterOverIsCutAtTheColumnLength() {
    List<String> roles = new ArrayList<>(roleNames(24));
    roles.add("r".repeat(ROLES_COLUMN_LENGTH - String.join(",", roles).length()));
    String joined = String.join(",", roles);
    assertThat(joined).hasSize(ROLES_COLUMN_LENGTH + 1);

    IdMsAuditRecord record = withRoles(roles, roles);

    assertThat(record.getDerivedRoles()).hasSize(ROLES_COLUMN_LENGTH);
    assertThat(record.getDerivedRoles()).isEqualTo(joined.substring(0, ROLES_COLUMN_LENGTH));
    assertThat(record.getTokenRoles()).hasSize(ROLES_COLUMN_LENGTH);
    assertThat(record.getTokenRoles()).isEqualTo(joined.substring(0, ROLES_COLUMN_LENGTH));
  }

  @Test
  @DisplayName("roles: a very long roles claim is cut at 256 and the other string is unaffected")
  void aVeryLongRolesClaimIsCutAtTheColumnLength() {
    List<String> claim = roleNames(5_000);
    String joined = String.join(",", claim);

    IdMsAuditRecord record = withRoles(List.of("busops"), claim);

    assertThat(record.getTokenRoles()).hasSize(ROLES_COLUMN_LENGTH);
    assertThat(record.getTokenRoles()).isEqualTo(joined.substring(0, ROLES_COLUMN_LENGTH));
    assertThat(record.getDerivedRoles()).isEqualTo("busops");
  }

  @Test
  @DisplayName("roles: a long derived string is cut on its own and the token string is unaffected")
  void aLongDerivedStringIsCutOnItsOwn() {
    List<String> derived = roleNames(5_000);

    IdMsAuditRecord record = withRoles(derived, List.of("devops"));

    assertThat(record.getDerivedRoles()).hasSize(ROLES_COLUMN_LENGTH);
    assertThat(record.getTokenRoles()).isEqualTo("devops");
  }

  @Test
  @DisplayName("roles: no roles given is stored as null")
  void noRolesGivenIsStoredAsNull() {
    IdMsAuditRecord record = withRoles(null, null);

    assertThat(record.getDerivedRoles()).isNull();
    assertThat(record.getTokenRoles()).isNull();
  }
}
