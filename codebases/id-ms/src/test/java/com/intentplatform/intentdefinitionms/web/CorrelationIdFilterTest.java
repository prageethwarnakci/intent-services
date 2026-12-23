package com.intentplatform.intentdefinitionms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class CorrelationIdFilterTest {

  @Autowired private MockMvc mockMvc;

  @Test
  void generatesCorrelationIdWhenMissing() throws Exception {
    var result = mockMvc.perform(get("/health")).andExpect(status().isOk()).andReturn();

    String correlationId = result.getResponse().getHeader(CorrelationIdFilter.HEADER_NAME);
    assertThat(correlationId).isNotBlank();
  }

  @Test
  void propagatesIncomingCorrelationId() throws Exception {
    String incoming = "test-correlation-id";

    var result =
        mockMvc
            .perform(get("/health").header(CorrelationIdFilter.HEADER_NAME, incoming))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getHeader(CorrelationIdFilter.HEADER_NAME)).isEqualTo(incoming);
  }

  @Test
  void discardsIncomingCorrelationIdContainingControlCharacters() throws Exception {
    String malicious = "abc\r\nFAKE-AUDIT-LINE=injected";

    var result =
        mockMvc
            .perform(get("/health").header(CorrelationIdFilter.HEADER_NAME, malicious))
            .andExpect(status().isOk())
            .andReturn();

    String returned = result.getResponse().getHeader(CorrelationIdFilter.HEADER_NAME);
    assertThat(returned).isNotEqualTo(malicious);
    assertThat(returned).doesNotContain("\r", "\n", "FAKE-AUDIT-LINE");
  }

  @Test
  void discardsIncomingCorrelationIdLongerThanTheAuditColumnLimit() throws Exception {
    String tooLong = "a".repeat(129);

    var result =
        mockMvc
            .perform(get("/health").header(CorrelationIdFilter.HEADER_NAME, tooLong))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getHeader(CorrelationIdFilter.HEADER_NAME))
        .isNotEqualTo(tooLong);
  }
}
