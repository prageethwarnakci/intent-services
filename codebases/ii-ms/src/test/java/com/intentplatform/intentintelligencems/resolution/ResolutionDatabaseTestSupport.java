package com.intentplatform.intentintelligencems.resolution;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts the service with its database on, and reads rows over a separate connection. */
@SpringBootTest(properties = "intent.external.postgres.enabled=true")
abstract class ResolutionDatabaseTestSupport {

  static final String SOURCE = "urn:intent-controller-ms";
  static final String TYPE = "IntentValidatedEvent";
  static final String HEADERS = "{\"ce-correlationid\":\"corr-1\"}";
  static final String EVENT = "{\"intentId\":\"example\",\"context\":{\"b\":1,\"a\":2}}";
  static final Duration LEASE = Duration.ofSeconds(60);

  @Autowired ResolutionStateRepository states;
  @Autowired ConsumedSequenceRepository sequences;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    PostgreSQLContainer postgres = SharedPostgres.container();
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
  }

  static JdbcTemplate sql() {
    PostgreSQLContainer postgres = SharedPostgres.container();
    return new JdbcTemplate(
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
  }

  static String newId(String prefix) {
    return prefix + "-" + UUID.randomUUID();
  }

  static AdmittedCreate create(String intentId, String ceId, long sequence) {
    return new AdmittedCreate(ceId, SOURCE, TYPE, sequence, intentId, HEADERS, EVENT, null);
  }

  /** Records a new pending, due intent and returns its id. */
  String recordedIntent() {
    String intentId = newId("intent");
    org.assertj.core.api.Assertions.assertThat(
            states.recordCreate(create(intentId, newId("ce"), 1)))
        .isEqualTo(RecordResult.RECORDED);
    return intentId;
  }

  Claim claimed(String intentId) {
    return states.claim(intentId, "worker-1", LEASE).orElseThrow();
  }

  static Map<String, Object> row(String intentId) {
    return sql().queryForMap("select * from intent_resolution_state where intent_id = ?", intentId);
  }

  static int count(String table, String column, String value) {
    return sql()
        .queryForObject(
            "select count(*) from " + table + " where " + column + " = ?", Integer.class, value);
  }

  static void expireLease(String intentId) {
    sql()
        .update(
            "update intent_resolution_state set lease_expires_at ="
                + " clock_timestamp() - interval '1 second' where intent_id = ?",
            intentId);
  }

  /** Sets a row to terminating as the slice that records a delete must (design section 3). */
  static void setTerminating(String intentId) {
    sql()
        .update(
            "update intent_resolution_state set state = 'terminating', next_try_at = null,"
                + " claim_owner = null, lease_expires_at = null, admitted_headers = null,"
                + " admitted_event = null where intent_id = ?",
            intentId);
  }
}
