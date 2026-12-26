package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The group fields of the audit record reach the seven new columns (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.13): the entity maps each field to the column
 * of the audit delta, a record with no group decision leaves all seven {@code null}, and the bounds
 * of {@link IdMsAuditRecordGroupContextTest} hold in the stored row. The raw columns are read with
 * JDBC so that the mapping is checked against the table, not against the entity itself.
 *
 * <p>H2 in PostgreSQL mode, like the rest of the suite.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-group;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IdMsAuditGroupColumnsPersistenceTest {

  private static final String GROUP_COLUMNS =
      "group_id, derived_roles, token_roles, peer_identity, decision, grant_source,"
          + " policy_version";

  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbcTemplate;

  private static IdMsAuditRecord record() {
    return new IdMsAuditRecord(
        "RETIRE_ACTIVE_SPECIFICATION",
        "ispec-group-1",
        "hospital-slice",
        "1.0.0",
        "ACTIVE",
        "RETIRED",
        "corr-group-1",
        "caller-1",
        "SUCCESS",
        "SPECIFICATION_RETIRED");
  }

  private List<String> storedGroupColumns(String auditId) {
    return jdbcTemplate.queryForObject(
        "select " + GROUP_COLUMNS + " from id_ms_audit where audit_id = ?",
        (rows, rowNumber) -> {
          List<String> values = new ArrayList<>();
          for (int column = 1; column <= 7; column++) {
            values.add(rows.getString(column));
          }
          return values;
        },
        auditId);
  }

  @Test
  @DisplayName("Storage: each group field is stored in its own column")
  void eachGroupFieldIsStoredInItsOwnColumn() {
    IdMsAuditRecord record = record();
    record.recordGroupDecision(
        "g1",
        List.of("busops"),
        List.of("busops", "devops"),
        "ic-ms",
        "OBSERVE_DENY",
        "platform",
        "0123abcd");

    IdMsAuditRecord saved = repository.saveAndFlush(record);

    assertThat(storedGroupColumns(saved.getAuditId()))
        .containsExactly(
            "g1", "busops", "busops,devops", "ic-ms", "OBSERVE_DENY", "platform", "0123abcd");
  }

  @Test
  @DisplayName("Storage: a record with no group decision is stored with all seven columns null")
  void aRecordWithNoGroupDecisionIsStoredWithTheSevenColumnsNull() {
    IdMsAuditRecord saved = repository.saveAndFlush(record());

    assertThat(storedGroupColumns(saved.getAuditId())).hasSize(7).containsOnlyNulls();
    assertThat(saved.getReasonCode()).isEqualTo("SPECIFICATION_RETIRED");
  }

  @Test
  @DisplayName("Storage: a malformed group id is stored as null and no part of it is stored")
  void aMalformedGroupIdIsStoredAsNull() {
    IdMsAuditRecord record = record();
    record.recordGroupDecision(
        "g1, g2 <script>", List.of("busops"), List.of("busops"), null, "DENY", "group", "hash-1");

    IdMsAuditRecord saved = repository.saveAndFlush(record);

    List<String> stored = storedGroupColumns(saved.getAuditId());
    assertThat(stored.get(0)).isNull();
    assertThat(stored.toString()).doesNotContain("script").doesNotContain("g1, g2");
    assertThat(stored.get(4)).isEqualTo("DENY");
  }

  @Test
  @DisplayName("Storage: a roles claim longer than its column is stored cut at 256")
  void aLongRolesClaimIsStoredCutAtTheColumnLength() {
    List<String> claim = new ArrayList<>();
    for (int i = 0; i < 1_000; i++) {
      claim.add("role-%04d".formatted(i));
    }
    String joined = String.join(",", claim);
    IdMsAuditRecord record = record();
    record.recordGroupDecision("g1", List.of("busops"), claim, null, "ALLOW", "group", "hash-1");

    IdMsAuditRecord saved = repository.saveAndFlush(record);

    List<String> stored = storedGroupColumns(saved.getAuditId());
    assertThat(stored.get(2)).hasSize(256).isEqualTo(joined.substring(0, 256));
    assertThat(stored.get(1)).isEqualTo("busops");
    assertThat(stored.get(0)).isEqualTo("g1");
  }
}
