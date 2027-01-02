package com.intentplatform.intentintelligencems.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentintelligencems.web.CorrelationIdFilter;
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
            .andReturn();

    String body = result.getResponse().getContentAsString();
    assertThat(body).contains("\"status\":400");
    assertThat(body).contains("\"error\":\"Bad Request\"");
    assertThat(body).contains("\"message\":\"boom\"");
    assertThat(body).contains("\"path\":\"/boom\"");
    assertThat(body).contains("\"correlationId\":\"corr-123\"");
  }

  @org.springframework.web.bind.annotation.RestController
  static class TestController {

    @GetMapping("/boom")
    String boom() {
      throw new ServiceException("boom");
    }
  }
}
