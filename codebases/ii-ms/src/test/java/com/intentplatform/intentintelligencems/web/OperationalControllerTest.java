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
class OperationalControllerTest {

  @Autowired private MockMvc mockMvc;

  @Test
  void healthShouldReturnOk() throws Exception {
    var result = mockMvc.perform(get("/health")).andExpect(status().isOk()).andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"UP\"");
    assertThat(result.getResponse().getContentAsString())
        .contains("Intent Intelligence MS is running");
  }

  @Test
  void readyShouldReturnOk() throws Exception {
    var result = mockMvc.perform(get("/ready")).andExpect(status().isOk()).andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"READY\"");
    assertThat(result.getResponse().getContentAsString())
        .contains("Intent Intelligence MS is ready to serve traffic");
  }
}
