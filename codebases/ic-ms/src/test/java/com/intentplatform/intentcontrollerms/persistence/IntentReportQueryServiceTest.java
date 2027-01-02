package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.persistence.IntentReportQueryService.IntentReportGetResult;
import com.intentplatform.intentcontrollerms.persistence.IntentReportQueryService.IntentReportListResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentreportquery;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentReportQueryServiceTest {

  @Autowired private IntentReportQueryService reportQueryService;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentReportRecordRepository reportRepository;

  private void seedIntent(String id) {
    intentRepository.save(
        new IntentRecord(
            id,
            IntentLifecycleStatus.ACTIVE,
            false,
            "seed",
            "ispec-1",
            "{\"id\":\"" + id + "\",\"name\":\"Seed Intent\"}"));
  }

  private void seedReport(String reportId, String intentId, String reportBody) {
    reportRepository.save(new IntentReportRecord(reportId, intentId, reportBody));
  }

  @Test
  void listReportsReturnsNewestFirstWithEnvelopeFields() throws InterruptedException {
    seedIntent("INT-REPORT-Q-001");
    seedReport("IR-INT-REPORT-Q-001-001", "INT-REPORT-Q-001", "{\"summary\":\"first\"}");
    Thread.sleep(5);
    seedReport("IR-INT-REPORT-Q-001-002", "INT-REPORT-Q-001", "{\"summary\":\"second\"}");

    IntentReportListResult result = reportQueryService.listReports("INT-REPORT-Q-001", null, false);

    assertThat(result.items())
        .extracting(node -> node.path("id").asText())
        .containsExactly("IR-INT-REPORT-Q-001-002", "IR-INT-REPORT-Q-001-001");
    assertThat(result.items().get(0).path("href").asText())
        .isEqualTo(
            "/intentManagement/v5/intent/INT-REPORT-Q-001/intentReport/IR-INT-REPORT-Q-001-002");
    assertThat(result.items().get(0).path("intent").path("id").asText())
        .isEqualTo("INT-REPORT-Q-001");
    assertThat(
            result
                .items()
                .get(0)
                .path("expression")
                .path("expressionValue")
                .path("summary")
                .asText())
        .isEqualTo("second");
    assertThat(result.items().get(0).path("@type").asText()).isEqualTo("IntentReport");
    assertThat(result.items().get(0).has("_links")).isTrue();
    assertThat(result.items().get(0).path("_links").has("list")).isFalse();
    assertThat(result.etag()).isEqualTo("intent-report-list-INT-REPORT-Q-001-v2");
  }

  @Test
  void listReportsReturnsEmptyListForIntentWithNoReports() {
    seedIntent("INT-REPORT-Q-EMPTY");

    IntentReportListResult result =
        reportQueryService.listReports("INT-REPORT-Q-EMPTY", null, false);

    assertThat(result.items()).isEmpty();
    assertThat(result.totalCount()).isZero();
  }

  @Test
  void listReportsThrowsResourceNotFoundForUnknownIntent() {
    assertThatThrownBy(() -> reportQueryService.listReports("INT-DOES-NOT-EXIST", null, false))
        .isInstanceOf(ResourceNotFoundException.class)
        .satisfies(
            ex ->
                assertThat(((ResourceNotFoundException) ex).getReason())
                    .isEqualTo("INTENT_NOT_FOUND"));
  }

  @Test
  void getReportReturnsEnvelopeWithListLink() {
    seedIntent("INT-REPORT-Q-003");
    seedReport("IR-INT-REPORT-Q-003-001", "INT-REPORT-Q-003", "{\"summary\":\"only report\"}");

    IntentReportGetResult result =
        reportQueryService.getReport("INT-REPORT-Q-003", "IR-INT-REPORT-Q-003-001", null, false);

    assertThat(result.body().path("id").asText()).isEqualTo("IR-INT-REPORT-Q-003-001");
    assertThat(result.body().path("_links").has("list")).isTrue();
    assertThat(result.body().path("_links").path("list").path("href").asText())
        .isEqualTo("/intentManagement/v5/intent/INT-REPORT-Q-003/intentReport");
    assertThat(result.etag()).isEqualTo("intent-report-IR-INT-REPORT-Q-003-001-v1");
    assertThat(result.lastModified()).isNotNull();
  }

  @Test
  void getReportThrowsResourceNotFoundForUnknownReportId() {
    seedIntent("INT-REPORT-Q-004");

    assertThatThrownBy(
            () ->
                reportQueryService.getReport("INT-REPORT-Q-004", "IR-DOES-NOT-EXIST", null, false))
        .isInstanceOf(ResourceNotFoundException.class)
        .satisfies(
            ex ->
                assertThat(((ResourceNotFoundException) ex).getReason())
                    .isEqualTo("INTENT_REPORT_NOT_FOUND"));
  }

  @Test
  void getReportThrowsResourceNotFoundWhenReportBelongsToADifferentIntent() {
    seedIntent("INT-REPORT-Q-005");
    seedIntent("INT-REPORT-Q-006");
    seedReport(
        "IR-INT-REPORT-Q-006-001", "INT-REPORT-Q-006", "{\"summary\":\"belongs elsewhere\"}");

    assertThatThrownBy(
            () ->
                reportQueryService.getReport(
                    "INT-REPORT-Q-005", "IR-INT-REPORT-Q-006-001", null, false))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void getReportThrowsResourceNotFoundForUnknownIntent() {
    assertThatThrownBy(
            () -> reportQueryService.getReport("INT-DOES-NOT-EXIST", "IR-ANYTHING", null, false))
        .isInstanceOf(ResourceNotFoundException.class)
        .satisfies(
            ex ->
                assertThat(((ResourceNotFoundException) ex).getReason())
                    .isEqualTo("INTENT_NOT_FOUND"));
  }

  @Test
  void getReportAppliesFieldsProjection() {
    seedIntent("INT-REPORT-Q-007");
    seedReport("IR-INT-REPORT-Q-007-001", "INT-REPORT-Q-007", "{\"summary\":\"projected\"}");

    IntentReportGetResult result =
        reportQueryService.getReport(
            "INT-REPORT-Q-007", "IR-INT-REPORT-Q-007-001", "id,href", false);

    assertThat(result.body().has("id")).isTrue();
    assertThat(result.body().has("href")).isTrue();
    assertThat(result.body().has("expression")).isFalse();
  }

  @Test
  void getReportBypassesCacheWhenRequested() {
    seedIntent("INT-REPORT-Q-008");
    seedReport("IR-INT-REPORT-Q-008-001", "INT-REPORT-Q-008", "{\"summary\":\"cached\"}");
    reportQueryService.getReport("INT-REPORT-Q-008", "IR-INT-REPORT-Q-008-001", null, false);

    IntentReportGetResult result =
        reportQueryService.getReport("INT-REPORT-Q-008", "IR-INT-REPORT-Q-008-001", null, true);

    assertThat(result.body().path("expression").path("expressionValue").path("summary").asText())
        .isEqualTo("cached");
  }
}
