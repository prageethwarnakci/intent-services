package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentcontrollerms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentcontrollerms.functional.support.FunctionalWireMockSupport;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleStatus;
import com.intentplatform.intentcontrollerms.persistence.IntentRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.IntentReportRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentReportRecordRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Functional coverage for {@code GET .../intent/{id}/intentReport} and {@code
 * .../intentReport/{reportId}} per {@code specs/ic-ms-functional-test-coverage/spec.md}'s
 * "IntentReport reads are covered positively and negatively" requirement. Reports are seeded
 * directly via the repositories (matching {@code IntentReportControllerTest}'s pattern), since IC
 * MS has no REST route that creates them -- they are produced internally.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentreportfunctional;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentReportFunctionalTest extends FunctionalWireMockSupport {

  @Autowired private TestRestTemplate restTemplate;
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

  private HttpEntity<Void> authorized(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(token);
    return new HttpEntity<>(headers);
  }

  @Test
  void listReportsSucceedsForBusopsAndDevops() {
    seedIntent("INT-REPORT-FN-001");
    seedReport("IR-INT-REPORT-FN-001-001", "INT-REPORT-FN-001", "{\"summary\":\"first\"}");

    ResponseEntity<String> busopsResponse =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-001/intentReport",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.busopsToken()),
            String.class);
    assertThat(busopsResponse.getStatusCode()).isEqualTo(HttpStatus.OK);

    ResponseEntity<String> devopsResponse =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-001/intentReport",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.devopsToken()),
            String.class);
    assertThat(devopsResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  void retrieveReportByIdSucceeds() {
    seedIntent("INT-REPORT-FN-002");
    seedReport("IR-INT-REPORT-FN-002-001", "INT-REPORT-FN-002", "{\"summary\":\"only report\"}");

    ResponseEntity<String> response =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-002/intentReport/IR-INT-REPORT-FN-002-001",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.devopsToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
  }

  @Test
  void reportRoutesAreRejectedForCallerWithoutGovernanceRole() {
    seedIntent("INT-REPORT-FN-003");

    ResponseEntity<String> response =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-003/intentReport",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.noGovernanceRoleToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void retrieveReportByIdIsRejectedForCallerWithoutGovernanceRole() {
    seedIntent("INT-REPORT-FN-005");
    seedReport("IR-INT-REPORT-FN-005-001", "INT-REPORT-FN-005", "{\"summary\":\"first\"}");

    ResponseEntity<String> response =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-005/intentReport/IR-INT-REPORT-FN-005-001",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.noGovernanceRoleToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void listReportsForUnknownIntentReturnsNotFound() {
    ResponseEntity<String> response =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-DOES-NOT-EXIST/intentReport",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.devopsToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void retrieveReportByIdRejectedForCallerWithoutGovernanceRoleDoesNotExposePerResourceTargets() {
    // ADR-016 task 3.4 (specs/ic-ms-per-resource-target-reporting/spec.md): existing IntentReport
    // authorisation and data-minimisation rules must apply to the new
    // observationSummary.resources[].targets projection exactly as they do to every other field --
    // no special-case exposure. Seeds a report body carrying a per-resource `targets` list
    // directly (bypassing the projection service, matching this class's existing seeding pattern)
    // so this test does not depend on task 3.2's production implementation, and asserts the
    // unauthorised caller is rejected identically to the existing no-per-resource-targets case
    // above, with the echoed target values never reaching the response body.
    seedIntent("INT-REPORT-FN-006");
    seedReport(
        "IR-INT-REPORT-FN-006-001",
        "INT-REPORT-FN-006",
        "{\"observationSummary\":{\"resources\":[{\"resourceId\":\"svc-3\",\"targets\":"
            + "[{\"name\":\"minLinkSpeedMbps\",\"target\":1000,\"observedValue\":100,"
            + "\"unit\":\"Mbps\"}]}]}}");

    ResponseEntity<String> response =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-006/intentReport/IR-INT-REPORT-FN-006-001",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.noGovernanceRoleToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody())
        .doesNotContain("minLinkSpeedMbps", "svc-3", "observationSummary");
  }

  @Test
  void retrieveReportForUnknownReportIdReturnsNotFound() {
    seedIntent("INT-REPORT-FN-004");

    ResponseEntity<String> response =
        restTemplate.exchange(
            "/intentManagement/v5/intent/INT-REPORT-FN-004/intentReport/IR-DOES-NOT-EXIST",
            HttpMethod.GET,
            authorized(FunctionalTestJwtSupport.devopsToken()),
            String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }
}
