package com.intentplatform.intentintelligencems.security;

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
   * spring-boot-4-1-migration Task 4.3 / design.md D4 (revised 2026-09-13): {@code SecurityConfig}
   * already carries an explicit {@code http.csrf(csrf -> csrf.disable())}, and Security 7.1.1 does
   * not change that default (CSRF was already on-by-default under 6.5.11, per the icb-ms/ic-ms
   * spikes' decompiled {@code HttpSecurityConfiguration} comparison) -- this asserts that posture
   * survives the Spring Boot 4.1.1 bump unmodified: a state-changing POST authenticated via HTTP
   * Basic (this service's auth model; not JWT-bearer) but carrying no CSRF token/header still
   * succeeds, rather than being rejected as it would be if CSRF enforcement were ever turned on for
   * this service.
   */
  @Test
  void postWithoutCsrfTokenSucceedsBecauseCsrfProtectionRemainsDisabled() throws Exception {
    mockMvc.perform(post("/private").with(user("tester"))).andExpect(status().isOk());
  }

  @org.springframework.web.bind.annotation.RestController
  static class PrivateController {

    @org.springframework.web.bind.annotation.GetMapping("/private")
    String privateEndpoint() {
      return "ok";
    }

    @org.springframework.web.bind.annotation.PostMapping("/private")
    String privateStateChangingEndpoint() {
      return "ok";
    }
  }
}
