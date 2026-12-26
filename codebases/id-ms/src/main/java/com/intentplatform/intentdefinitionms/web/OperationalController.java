package com.intentplatform.intentdefinitionms.web;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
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
}
