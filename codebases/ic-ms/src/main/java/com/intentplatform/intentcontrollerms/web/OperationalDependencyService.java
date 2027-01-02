package com.intentplatform.intentcontrollerms.web;

import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Backs `/ready` per ic_ms_design_brief.md's readiness dependency table: DB readiness is required
 * for normal IC MS resource operations, while Kafka/outbox/webhook/cache readiness must not block
 * API readiness (they degrade gracefully on their own). A {@link
 * org.springframework.dao.DataAccessException} from the probe query propagates to {@link
 * com.intentplatform.intentcontrollerms.error.GlobalExceptionHandler}, which already maps it to 503
 * SERVICE_UNAVAILABLE.
 */
@Service
public class OperationalDependencyService {

  private final JdbcTemplate jdbcTemplate;

  public OperationalDependencyService(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Map<String, Object> readinessPayload() {
    jdbcTemplate.queryForObject("select 1", Integer.class);
    return Map.of(
        "status", "READY",
        "message", "Intent Controller MS is ready to serve traffic",
        "dependencies", Map.of("database", "UP"));
  }
}
