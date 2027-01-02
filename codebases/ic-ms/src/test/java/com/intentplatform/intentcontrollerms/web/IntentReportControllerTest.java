package com.intentplatform.intentcontrollerms.web;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleStatus;
import com.intentplatform.intentcontrollerms.persistence.IntentRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.IntentReportRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentReportRecordRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentreportcontroller;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentReportControllerTest {

  @Autowired private MockMvc mockMvc;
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
  void listReportsReturns200WithCountAndCachingHeaders() throws Exception {
    seedIntent("INT-REPORT-C-001");
    seedReport("IR-INT-REPORT-C-001-001", "INT-REPORT-C-001", "{\"summary\":\"first\"}");

    mockMvc
        .perform(
            get("/intentManagement/v5/intent/INT-REPORT-C-001/intentReport")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(header().string("X-Total-Count", "1"))
        .andExpect(header().string("X-Result-Count", "1"))
        .andExpect(header().string("Cache-Control", "private, max-age=60"))
        .andExpect(header().exists("ETag"))
        .andExpect(jsonPath("$[0].id").value("IR-INT-REPORT-C-001-001"));
  }

  @Test
  void listReportsForUnknownIntentReturns404() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intent/INT-DOES-NOT-EXIST/intentReport")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isNotFound())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.reason").value("INTENT_NOT_FOUND"));
  }

  @Test
  void retrieveReportReturns200WithHeadersAndBody() throws Exception {
    seedIntent("INT-REPORT-C-002");
    seedReport("IR-INT-REPORT-C-002-001", "INT-REPORT-C-002", "{\"summary\":\"only report\"}");

    mockMvc
        .perform(
            get("/intentManagement/v5/intent/INT-REPORT-C-002/intentReport/IR-INT-REPORT-C-002-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(
            header()
                .string(
                    "Content-Location",
                    "/intentManagement/v5/intent/INT-REPORT-C-002/intentReport/IR-INT-REPORT-C-002-001"))
        .andExpect(header().string("Cache-Control", "private, max-age=300"))
        .andExpect(header().exists("ETag"))
        .andExpect(jsonPath("$.id").value("IR-INT-REPORT-C-002-001"))
        .andExpect(jsonPath("$.expression.expressionValue.summary").value("only report"));
  }

  @Test
  void retrieveReportForUnknownReportIdReturns404() throws Exception {
    seedIntent("INT-REPORT-C-003");

    mockMvc
        .perform(
            get("/intentManagement/v5/intent/INT-REPORT-C-003/intentReport/IR-DOES-NOT-EXIST")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isNotFound())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.reason").value("INTENT_REPORT_NOT_FOUND"));
  }
}
