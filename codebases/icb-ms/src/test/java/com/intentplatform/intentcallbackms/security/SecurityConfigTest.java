package com.intentplatform.intentcallbackms.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@Import(SecurityConfigTest.PrivateController.class)
class SecurityConfigTest {

  @Autowired private MockMvc mockMvc;

  @Test
  void nonOperationalEndpointsRequireAuthentication() throws Exception {
    mockMvc.perform(get("/private")).andExpect(status().isUnauthorized());
  }

  @Test
  void authenticatedRequestCanReachPastSecurityFilter() throws Exception {
    mockMvc.perform(get("/private").with(user("tester"))).andExpect(status().isOk());
  }

  /**
   * spring-boot-4-1-migration Task 6.3 / design.md D4 (revised 2026-09-13): {@code SecurityConfig}
   * already carries an explicit {@code http.csrf(csrf -> csrf.disable())}, and Security 7.1.1 does
   * not change that default (CSRF was already on-by-default under 6.5.11, per this service's own
   * Task 1.7 spike decompiling {@code HttpSecurityConfiguration} across both versions). This
   * regression test pins that posture surviving the Spring Boot 4.1.1 bump unmodified: a
   * state-changing, authenticated POST with no CSRF token/header still succeeds, rather than being
   * rejected with 403 as it would be if CSRF enforcement were ever turned on for this service.
   */
  @Test
  void postWithoutCsrfTokenSucceedsBecauseCsrfProtectionRemainsDisabled() throws Exception {
    mockMvc.perform(post("/private").with(user("tester"))).andExpect(status().isCreated());
  }

  @org.springframework.web.bind.annotation.RestController
  static class PrivateController {

    @org.springframework.web.bind.annotation.GetMapping("/private")
    String privateEndpoint() {
      return "ok";
    }

    @org.springframework.web.bind.annotation.PostMapping("/private")
    @org.springframework.web.bind.annotation.ResponseStatus(
        org.springframework.http.HttpStatus.CREATED)
    String privateCreateEndpoint() {
      return "created";
    }
  }
}
