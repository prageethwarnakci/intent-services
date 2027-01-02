package com.intentplatform.intentdefinitionms.web;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OperationalController {

  private final OperationalDependencyService dependencyService;

  public OperationalController(OperationalDependencyService dependencyService) {
    this.dependencyService = dependencyService;
  }

  @GetMapping("/health")
  public ResponseEntity<Map<String, Object>> health() {
    return ResponseEntity.ok()
        .header("Content-Language", "en-AU")
        .header("X-Platform-Extension", "true")
        .body(
            Map.of(
                "status", "UP",
                "message", "Intent Definition MS is running",
                "service", "intent-definition-ms"));
  }

  @GetMapping("/ready")
  public ResponseEntity<Map<String, Object>> ready() {
    return ResponseEntity.ok()
        .header("Content-Language", "en-AU")
        .header("X-Platform-Extension", "true")
        .body(dependencyService.readinessPayload());
  }

  /**
   * The probes answer GET only. Spring would serve HEAD from the GET handler and answer OPTIONS by
   * itself, so both are mapped here and refused with the common 405 error (ID MS specification
   * sections 2.3 and 3.15). The security rules and the group check have already run by this point.
   */
  @RequestMapping(
      value = {"/health", "/ready"},
      method = {RequestMethod.HEAD, RequestMethod.OPTIONS})
  public ResponseEntity<Void> onlyGet(HttpServletRequest request)
      throws HttpRequestMethodNotSupportedException {
    throw new HttpRequestMethodNotSupportedException(
        request.getMethod(), List.of(HttpMethod.GET.name()));
  }
}
