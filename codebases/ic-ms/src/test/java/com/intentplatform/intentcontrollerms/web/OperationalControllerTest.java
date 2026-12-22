package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class OperationalControllerTest {

  @Autowired private MockMvc mockMvc;
  @MockitoBean private OperationalDependencyService dependencyService;

  @Test
  void healthShouldReturnOk() throws Exception {
    var result = mockMvc.perform(get("/health")).andExpect(status().isOk()).andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"UP\"");
    assertThat(result.getResponse().getContentAsString())
        .contains("Intent Controller MS is running");
  }

  @Test
  void readyShouldReturnOk() throws Exception {
    when(dependencyService.readinessPayload())
        .thenReturn(
            java.util.Map.of(
                "status", "READY",
                "message", "Intent Controller MS is ready to serve traffic",
                "dependencies", java.util.Map.of("database", "UP")));

    var result = mockMvc.perform(get("/ready")).andExpect(status().isOk()).andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"READY\"");
    assertThat(result.getResponse().getContentAsString())
        .contains("Intent Controller MS is ready to serve traffic");
  }

  @Test
  void readyShouldReturn503WhenDatabaseUnavailable() throws Exception {
    when(dependencyService.readinessPayload())
        .thenThrow(new DataAccessResourceFailureException("db unreachable"));

    mockMvc
        .perform(get("/ready"))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("Retry-After", "30"))
        .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
        .andExpect(jsonPath("$.reason").value("IC_MS_DATABASE_UNAVAILABLE"))
        .andExpect(jsonPath("$.status").value(503));
  }
}
