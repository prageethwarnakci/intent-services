package com.intentplatform.intentintelligencems.web;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OperationalController {

  @GetMapping("/health")
  public ResponseEntity<Map<String, Object>> health() {
    return ResponseEntity.ok(
        Map.of(
            "status", "UP",
            "message", "Intent Intelligence MS is running"));
  }

  @GetMapping("/ready")
  public ResponseEntity<Map<String, Object>> ready() {
    return ResponseEntity.ok(
        Map.of(
            "status", "READY",
            "message", "Intent Intelligence MS is ready to serve traffic"));
  }
}
