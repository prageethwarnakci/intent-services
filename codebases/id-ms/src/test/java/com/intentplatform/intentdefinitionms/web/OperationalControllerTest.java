package com.intentplatform.intentdefinitionms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.intentplatform.intentdefinitionms.error.DependencyUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class OperationalControllerTest {

  @Autowired private MockMvc mockMvc;

  @MockitoBean private OperationalDependencyService dependencyService;

  @Test
  void healthShouldReturnOk() throws Exception {
    var result =
        mockMvc
            .perform(get("/health"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(jsonPath("$.status").value("UP"))
            .andExpect(jsonPath("$.message").value("Intent Definition MS is running"))
            .andExpect(jsonPath("$.service").value("intent-definition-ms"))
            .andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"UP\"");
    assertThat(result.getResponse().getContentAsString())
        .contains("Intent Definition MS is running");
  }

  @Test
  void readyShouldReturnOk() throws Exception {
    when(dependencyService.readinessPayload())
        .thenReturn(
            java.util.Map.of(
                "status", "READY",
                "message", "Intent Definition MS is ready to serve traffic",
                "dependencies", java.util.Map.of("database", "UP")));
    var result =
        mockMvc
            .perform(get("/ready"))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(jsonPath("$.status").value("READY"))
            .andExpect(
                jsonPath("$.message").value("Intent Definition MS is ready to serve traffic"))
            .andExpect(jsonPath("$.dependencies.database").value("UP"))
            .andReturn();

    assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"READY\"");
    assertThat(result.getResponse().getContentAsString())
        .contains("Intent Definition MS is ready to serve traffic");
  }

  @Test
  void readyShouldReturn503WhenDatabaseUnavailable() throws Exception {
    when(dependencyService.readinessPayload())
        .thenThrow(
            new DependencyUnavailableException(
                "IntentSpecification service is temporarily unavailable because the persistence layer cannot be accessed."));

    var result =
        mockMvc
            .perform(get("/ready"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string("Retry-After", "30"))
            .andExpect(header().string("Content-Language", "en-AU"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
            .andExpect(jsonPath("$.reason").value("ID_MS_DATABASE_UNAVAILABLE"))
            .andExpect(jsonPath("$.status").value(503))
            .andReturn();

    assertThat(result.getResponse().getContentAsString())
        .contains("\"reason\":\"ID_MS_DATABASE_UNAVAILABLE\"");
  }
}
