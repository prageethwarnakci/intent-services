package com.intentplatform.intentdefinitionms.web;

import com.intentplatform.intentdefinitionms.error.DependencyUnavailableException;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class OperationalDependencyService {

  private final JdbcTemplate jdbcTemplate;

  public OperationalDependencyService(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Map<String, Object> readinessPayload() {
    try {
      Integer result = jdbcTemplate.queryForObject("select 1", Integer.class);
      if (result == null || result != 1) {
        throw new DependencyUnavailableException(
            "IntentSpecification service is temporarily unavailable because the persistence layer cannot be accessed.");
      }
      return Map.of(
          "status", "READY",
          "message", "Intent Definition MS is ready to serve traffic",
          "dependencies", Map.of("database", "UP"));
    } catch (DataAccessException exception) {
      throw new DependencyUnavailableException(
          "IntentSpecification service is temporarily unavailable because the persistence layer cannot be accessed.");
    }
  }
}
