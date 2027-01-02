package com.intentplatform.intentintelligencems.web;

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
}
