package com.intentplatform.intentcontrollerms.web;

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
    return ResponseEntity.ok(
        Map.of(
            "status", "UP",
            "message", "Intent Controller MS is running"));
  }

  @GetMapping("/ready")
  public ResponseEntity<Map<String, Object>> ready() {
    return ResponseEntity.ok(dependencyService.readinessPayload());
  }
}
