package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentreport;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentReportRecordRepositoryTest {

  @Autowired private IntentRecordRepository intentRecordRepository;

  @Autowired private IntentReportRecordRepository repository;

  @Autowired private JdbcTemplate jdbcTemplate;

  @Test
  void flywayCreatesTheIntentReportTable() {
    Integer tableCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTENT_REPORT'",
            Integer.class);

    assertThat(tableCount).isEqualTo(1);
  }

  @Test
  void repositoryPersistsReportLinkedToIntentAndFindsByIntentIdNewestFirst()
      throws InterruptedException {
    intentRecordRepository.save(
        new IntentRecord(
            "INT-REPORT-001",
            IntentLifecycleStatus.ACTIVE,
            false,
            "Active",
            "ispec-1",
            "{\"name\":\"Reported intent\"}"));

    repository.save(
        new IntentReportRecord(
            "IR-INT-REPORT-001-001", "INT-REPORT-001", "{\"summary\":\"first report\"}"));
    Thread.sleep(5);
    repository.save(
        new IntentReportRecord(
            "IR-INT-REPORT-001-002", "INT-REPORT-001", "{\"summary\":\"second report\"}"));

    assertThat(repository.findByIntentIdOrderByCreatedAtDesc("INT-REPORT-001"))
        .extracting(IntentReportRecord::getId)
        .containsExactly("IR-INT-REPORT-001-002", "IR-INT-REPORT-001-001");
  }

  @Test
  void repositoryReturnsEmptyListForIntentWithNoReports() {
    assertThat(repository.findByIntentIdOrderByCreatedAtDesc("INT-NO-REPORTS")).isEmpty();
  }
}
