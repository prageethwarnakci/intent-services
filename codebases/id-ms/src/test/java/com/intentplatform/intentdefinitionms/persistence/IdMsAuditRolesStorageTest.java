package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * An empty set of roles and a set that was not supplied are stored differently (OpenSpec change
 * {@code id-ms-group-authorization-phase-2-observe}, task 2.13; capability {@code
 * id-ms-group-audit}, requirement "The audit table gains seven nullable columns and nothing else
 * changes": "an empty set of roles SHALL be stored as the empty string and a set that was not
 * supplied as null"). The two differ on purpose: a checked request whose token has no roles must
 * not look like a request that was not checked.
 *
 * <p>The entity is checked in memory and again after a round trip through the table, read with JDBC
 * so the stored value is seen, not the entity's. H2 in PostgreSQL mode; unlike some databases
 * (Oracle stores an empty string as null), H2 and PostgreSQL keep the empty string, so a round trip
 * on another database could differ.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-roles;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IdMsAuditRolesStorageTest {

  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbcTemplate;

  private static IdMsAuditRecord recordWithRoles(
      java.util.Collection<String> derived, java.util.Collection<String> token) {
    IdMsAuditRecord record =
        new IdMsAuditRecord(
            "RETIRE_ACTIVE_SPECIFICATION",
            "ispec-roles-1",
            "hospital-slice",
            "1.0.0",
            "ACTIVE",
            "RETIRED",
            "corr-roles-1",
            "caller-1",
            "SUCCESS",
            "SPECIFICATION_RETIRED");
    record.recordGroupDecision("g1", derived, token, null, "ALLOW", "group", "hash-1");
    return record;
  }

  private List<String> storedRoles(IdMsAuditRecord saved) {
    return jdbcTemplate.queryForObject(
        "select derived_roles, token_roles from id_ms_audit where audit_id = ?",
        (rows, rowNumber) -> {
          java.util.ArrayList<String> values = new java.util.ArrayList<>();
          values.add(rows.getString(1));
          values.add(rows.getString(2));
          return values;
        },
        saved.getAuditId());
  }

  @Test
  @DisplayName("Roles: an empty set of roles is the empty string, never null")
  void anEmptySetIsTheEmptyString() {
    IdMsAuditRecord record = recordWithRoles(Set.of(), List.of());

    assertThat(record.getDerivedRoles()).isNotNull().isEmpty();
    assertThat(record.getTokenRoles()).isNotNull().isEmpty();
  }

  @Test
  @DisplayName("Roles: a set that was not supplied is null, never the empty string")
  void aSetThatWasNotSuppliedIsNull() {
    IdMsAuditRecord record = recordWithRoles(null, null);

    assertThat(record.getDerivedRoles()).isNull();
    assertThat(record.getTokenRoles()).isNull();
  }

  @Test
  @DisplayName("Roles: the two differ within one record, each as it was given")
  void theTwoDifferWithinOneRecord() {
    IdMsAuditRecord emptyDerived = recordWithRoles(List.of(), null);
    IdMsAuditRecord emptyToken = recordWithRoles(null, List.of());

    assertThat(emptyDerived.getDerivedRoles()).isEmpty();
    assertThat(emptyDerived.getTokenRoles()).isNull();
    assertThat(emptyToken.getDerivedRoles()).isNull();
    assertThat(emptyToken.getTokenRoles()).isEmpty();
  }

  @Test
  @DisplayName("Roles: the empty string and null are what the table holds after a round trip")
  void theTableHoldsTheEmptyStringAndNull() {
    IdMsAuditRecord saved = repository.saveAndFlush(recordWithRoles(List.of(), null));

    List<String> stored = storedRoles(saved);

    assertThat(stored.get(0)).as("derived_roles").isNotNull().isEmpty();
    assertThat(stored.get(1)).as("token_roles").isNull();
  }
}
