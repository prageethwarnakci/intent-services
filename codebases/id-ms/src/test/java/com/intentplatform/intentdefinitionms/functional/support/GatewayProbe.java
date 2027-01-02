package com.intentplatform.intentdefinitionms.functional.support;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * A test-only controller below {@code /tmf-api/intentManagement/v5} (OpenSpec change {@code
 * feat-1774-platform-binding-gateway-calls}, decision D3). The production routes of the inbound
 * TMF921 interface do not exist yet, so the group steps of a gateway call are tested on these
 * routes. The controller serves a fixed body and does nothing else: the group decision, the roles
 * and the audit record all come from the security chain in front of it. Import {@link Config} into
 * a {@code @SpringBootTest}.
 */
public final class GatewayProbe {

  /** The prefix of the probe routes, the same prefix the gateway calls use. */
  public static final String BASE = "/tmf-api/intentManagement/v5/probe";

  /** A read route. */
  public static final String READ = BASE + "/read";

  /** A write route. */
  public static final String WRITE = BASE + "/write";

  private GatewayProbe() {}

  /**
   * The probe routes. The class is marked as a test component, which component scanning skips, so
   * only {@link Config} registers it and no other test context serves these routes.
   */
  @TestComponent
  @Controller
  @RequestMapping(BASE)
  @ResponseBody
  public static class ProbeRoutes {

    @GetMapping(value = "/read", produces = MediaType.APPLICATION_JSON_VALUE)
    String read() {
      return "{\"probe\":\"read\"}";
    }

    @PostMapping(value = "/write", produces = MediaType.APPLICATION_JSON_VALUE)
    String write() {
      return "{\"probe\":\"write\"}";
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    ProbeRoutes gatewayProbeController() {
      return new ProbeRoutes();
    }
  }
}
