package com.intentplatform.intentdefinitionms.functional.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The audit row reader returns every column except the timestamp and the service name, and its
 * expectation checks each of them except the correlation id (the audit id only as not blank).
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-row-reader;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRowReaderTest {

  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;

  private static void pause() {
    try {
      Thread.sleep(20);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private String write(String operation) {
    return write(operation, "v1");
  }

  private String write(String operation, String policyVersion) {
    String correlation = "reader-" + UUID.randomUUID();
    IdMsAuditRecord record =
        new IdMsAuditRecord(
            operation,
            "res-1",
            "key-1",
            null,
            "DRAFT",
            "ACTIVE",
            correlation,
            "caller-1",
            "SUCCESS",
            null);
    record.recordGroupDecision(
        "g1", List.of("busops"), List.of("busops"), "peer-1", "ALLOW", "platform", policyVersion);
    repository.saveAndFlush(record);
    return correlation;
  }

  @Test
  void theReaderReturnsTheColumnsOfARow() {
    String correlation = write("GET /reader/one");
    AuditRowReader.Row row = new AuditRowReader(jdbc).onlyOfCorrelation(correlation);
    AuditRowReader.expect("GET /reader/one")
        .resourceId("res-1")
        .specKey("key-1")
        .statuses("DRAFT", "ACTIVE")
        .caller("caller-1")
        .group("g1", "busops", "busops", "peer-1")
        .decision("ALLOW", "platform")
        .policyVersion("v1")
        .matches(row);
    assertThat(row.correlationId()).isEqualTo(correlation);
  }

  @Test
  void theNewestRowOfAnOperationComesFirst() {
    write("GET /reader/two");
    pause();
    String newest = write("GET /reader/two");
    List<AuditRowReader.Row> rows =
        new AuditRowReader(jdbc).newestOfOperation("GET /reader/two", 2);
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).correlationId()).isEqualTo(newest);
  }

  @Test
  void anExpectationThatDiffersInOneFieldFails() {
    AuditRowReader.Row row = new AuditRowReader(jdbc).onlyOfCorrelation(write("GET /reader/three"));
    assertThatThrownBy(
            () ->
                AuditRowReader.expect("GET /reader/three")
                    .resourceId("res-1")
                    .specKey("key-1")
                    .statuses("DRAFT", "ACTIVE")
                    .caller("caller-1")
                    .group("g1", "busops", "busops", "peer-1")
                    .decision("DENY", "platform")
                    .matches(row))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("decision");
  }

  @Test
  void aPolicyVersionThatDiffersFails() {
    AuditRowReader.Row row = new AuditRowReader(jdbc).onlyOfCorrelation(write("GET /reader/four"));
    assertThatThrownBy(
            () ->
                AuditRowReader.expect("GET /reader/four")
                    .resourceId("res-1")
                    .specKey("key-1")
                    .statuses("DRAFT", "ACTIVE")
                    .caller("caller-1")
                    .group("g1", "busops", "busops", "peer-1")
                    .decision("ALLOW", "platform")
                    .policyVersion("v2")
                    .matches(row))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("policyVersion");
  }

  @Test
  void aDecisionRecordWithoutTheRulesFileHashFailsTheDefault() {
    AuditRowReader.Row row = new AuditRowReader(jdbc).onlyOfCorrelation(write("GET /reader/five"));
    assertThatThrownBy(
            () ->
                AuditRowReader.expect("GET /reader/five")
                    .resourceId("res-1")
                    .specKey("key-1")
                    .statuses("DRAFT", "ACTIVE")
                    .caller("caller-1")
                    .group("g1", "busops", "busops", "peer-1")
                    .decision("ALLOW", "platform")
                    .matches(row))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("policyVersion");
  }

  private static final String HASH_A = "a".repeat(64);
  private static final String HASH_B = "b".repeat(63) + "c";

  private static AuditRowReader.Expect decisionOf(String operation) {
    return AuditRowReader.expect(operation)
        .resourceId("res-1")
        .specKey("key-1")
        .statuses("DRAFT", "ACTIVE")
        .caller("caller-1")
        .group("g1", "busops", "busops", "peer-1")
        .decision("ALLOW", "platform");
  }

  @Test
  void aDifferentValidLookingHashFailsTheExactValue() {
    AuditRowReader.Row row =
        new AuditRowReader(jdbc).onlyOfCorrelation(write("GET /reader/six", HASH_A));
    decisionOf("GET /reader/six").policyVersion(HASH_A).matches(row);
    decisionOf("GET /reader/six").decidedUnder(HASH_A).matches(row);
    assertThatThrownBy(() -> decisionOf("GET /reader/six").policyVersion(HASH_B).matches(row))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("policyVersion");
    assertThatThrownBy(() -> decisionOf("GET /reader/six").decidedUnder(HASH_B).matches(row))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("policyVersion");
  }

  @Test
  void theFormCheckAloneAcceptsAnyValidLookingHash() {
    AuditRowReader.Row row =
        new AuditRowReader(jdbc).onlyOfCorrelation(write("GET /reader/seven", HASH_B));
    decisionOf("GET /reader/seven").matches(row);
  }

  @Test
  void aRecordWithoutADecisionExpectsNoPolicyVersionEvenWhenDecidedUnderIsNamed() {
    String correlation = "reader-" + UUID.randomUUID();
    repository.saveAndFlush(
        new IdMsAuditRecord(
            "GET /reader/eight",
            null,
            null,
            null,
            null,
            null,
            correlation,
            "caller-1",
            "SUCCESS",
            null));
    AuditRowReader.Row row = new AuditRowReader(jdbc).onlyOfCorrelation(correlation);
    AuditRowReader.expect("GET /reader/eight").caller("caller-1").decidedUnder(HASH_A).matches(row);
  }
}
