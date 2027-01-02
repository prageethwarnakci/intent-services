package com.intentplatform.intentcontrollerms.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentcontrollerms.web.CorrelationIdFilter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;

@SpringBootTest
@AutoConfigureMockMvc
@Import(GlobalExceptionHandlerTest.TestController.class)
class GlobalExceptionHandlerTest {

  @Autowired private MockMvc mockMvc;

  @Test
  void serviceExceptionIsRenderedAsStructuredError() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/boom")
                    .with(user("tester"))
                    .header(CorrelationIdFilter.HEADER_NAME, "corr-123")
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isBadRequest())
            .andExpect(header().string("X-Platform-Extension", "false"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"BAD_REQUEST\"");
    assertThat(body).contains("\"reason\":\"BAD_REQUEST\"");
    assertThat(body).contains("\"message\":\"boom\"");
    assertThat(body).contains("\"status\":400");
    assertThat(body).contains("\"@type\":\"Error\"");
  }

  @Test
  void validationFailedExceptionIsRenderedWithGovernedReasonAnd422() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/boom-validation").with(user("tester")).accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(header().string("X-Platform-Extension", "false"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"VALIDATION_FAILED\"");
    assertThat(body).contains("\"reason\":\"EXPRESSION_IRI_REQUIRED\"");
    assertThat(body).contains("\"status\":422");
  }

  @Test
  void optimisticLockingFailureIsRenderedAsPrecondition412() throws Exception {
    // CR-012: a genuine concurrent-write race (JPA @Version conflict) must read to the client the
    // same way an If-Match mismatch does -- "re-fetch and retry" -- not the generic 503 the
    // broader DataAccessException handler below it would otherwise apply.
    var result =
        mockMvc
            .perform(
                get("/boom-optimistic-lock")
                    .with(user("tester"))
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isPreconditionFailed())
            .andExpect(header().string("X-Platform-Extension", "false"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"PRECONDITION_FAILED\"");
    assertThat(body).contains("\"reason\":\"ETAG_MISMATCH\"");
    assertThat(body).contains("\"status\":412");
  }

  /**
   * IC-AC-018: a request parameter that cannot be converted to its declared type is a 400
   * BAD_REQUEST with a generic message that does not echo the caller's raw value.
   */
  @Test
  void argumentTypeMismatchIsRenderedAsGeneric400WithoutEchoingTheValue() throws Exception {
    var result =
        mockMvc
            .perform(
                get("/boom-type-mismatch")
                    .param("n", "caller-secret-value")
                    .with(user("tester"))
                    .accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isBadRequest())
            .andExpect(header().string("X-Platform-Extension", "false"))
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"code\":\"BAD_REQUEST\"");
    assertThat(body).contains("\"reason\":\"BAD_REQUEST\"");
    assertThat(body).contains("\"message\":\"The request body or parameters are invalid.\"");
    assertThat(body).contains("\"status\":400");
    assertThat(body).doesNotContain("caller-secret-value");
  }

  /** IC-AC-032: an unexpected 500 error carries X-Platform-Extension false. */
  @Test
  void unexpectedExceptionIsRenderedAs500WithPlatformExtensionFalse() throws Exception {
    mockMvc
        .perform(get("/boom-unexpected").with(user("tester")).accept(MediaType.APPLICATION_JSON))
        .andExpect(status().isInternalServerError())
        .andExpect(header().string("X-Platform-Extension", "false"));
  }

  @org.springframework.web.bind.annotation.RestController
  static class TestController {

    @GetMapping("/boom-type-mismatch")
    String boomTypeMismatch(@org.springframework.web.bind.annotation.RequestParam int n) {
      return "n=" + n;
    }

    @GetMapping("/boom")
    String boom() {
      throw new ServiceException("boom");
    }

    @GetMapping("/boom-validation")
    String boomValidation() {
      throw new ValidationFailedException(
          "EXPRESSION_IRI_REQUIRED",
          "Runtime Intent create/update requests must include expression.iri.");
    }

    @GetMapping("/boom-unexpected")
    String boomUnexpected() {
      throw new IllegalStateException("unexpected");
    }

    @GetMapping("/boom-optimistic-lock")
    String boomOptimisticLock() {
      throw new org.springframework.orm.ObjectOptimisticLockingFailureException(
          "IntentRecord", "INT-RACE-001");
    }
  }
}
