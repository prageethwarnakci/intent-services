package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FailureInjectingJdbcTemplate;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for {@code GET /health} and {@code GET /ready}, including the
 * database-unavailable {@code 503} path proven with a real (not mocked) {@code DataAccessException}
 * over real HTTP -- see {@link FailureInjectingJdbcTemplate}.
 */
@Import(FailureInjectingJdbcTemplate.Config.class)
class OperationalEndpointsFunctionalTest extends FunctionalTestBase {

  @Autowired private FailureInjectingJdbcTemplate failureInjectingJdbcTemplate;

  @AfterEach
  void resetFailureToggle() {
    // Never leave the toggle set -- a leak would fail every DB-backed call in later tests.
    failureInjectingJdbcTemplate.forceFailure(false);
  }

  @Test
  void healthCheckSucceedsUnauthenticated() {
    ResponseEntity<String> response =
        restTemplate.exchange(url("/health"), HttpMethod.GET, HttpEntity.EMPTY, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("\"status\":\"UP\"");
  }

  @Test
  void readinessSucceedsWhenDatabaseIsReachable() {
    ResponseEntity<String> response =
        restTemplate.exchange(url("/ready"), HttpMethod.GET, HttpEntity.EMPTY, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).contains("\"status\":\"READY\"");
  }

  @Test
  void readinessFailsClosedWhenDatabaseIsUnavailable() {
    failureInjectingJdbcTemplate.forceFailure(true);

    ResponseEntity<String> response =
        restTemplate.exchange(url("/ready"), HttpMethod.GET, HttpEntity.EMPTY, String.class);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("30");
    assertThat(response.getBody()).contains("\"reason\":\"ID_MS_DATABASE_UNAVAILABLE\"");

    // Verify the toggle actually resets and doesn't leak into a later call within this test.
    failureInjectingJdbcTemplate.forceFailure(false);
    ResponseEntity<String> followUp =
        restTemplate.exchange(url("/ready"), HttpMethod.GET, HttpEntity.EMPTY, String.class);
    assertThat(followUp.getStatusCode()).isEqualTo(HttpStatus.OK);
  }
}
