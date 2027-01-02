package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.h2Url;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.TimeZone;
import java.util.stream.Stream;
import org.h2.util.DateTimeUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The cutoff of the purge does not move with the zone of the JVM (OpenSpec change {@code
 * id-ms-audit-retention}, task 3.2, design risk "Clock"; ID-AC-048). {@code audit_timestamp} is a
 * {@code timestamp} without time zone, so a cutoff bound in the wrong way would sit a whole zone
 * offset away from the rows that Hibernate writes, and no UTC-only test would see it.
 *
 * <p>For each zone the class sets the default zone of the JVM, makes H2 follow it, and starts a
 * whole application under it, so that every connection and the Hibernate session factory are made
 * in that zone, as on a host that starts in it. Rows are written through Hibernate and moved to one
 * hour each side of each cutoff; a run must delete exactly the two outside. The zone is restored in
 * {@code finally}. Surefire runs the test classes of this module one after another, in one JVM,
 * with no parallel setting, so no other test sees the changed zone. The first zone is UTC, as a
 * control for the harness.
 *
 * <p>What this cannot show: H2 follows the JVM zone, but PostgreSQL's driver and session zone are a
 * different path, so the PostgreSQL leg of the same fact is shown on the kind stack (task 5.3).
 */
class AuditRetentionTimeZoneTest {

  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final String POST = "POST /intentManagement/v5/intentSpecification/unmatched";

  static Stream<String> zones() {
    return Stream.of("UTC", "Pacific/Kiritimati", "Pacific/Pago_Pago");
  }

  @ParameterizedTest(name = "JVM zone {0}")
  @MethodSource("zones")
  @DisplayName("ID-AC-048: the cutoff is the same instant whatever the default zone of the JVM")
  void theCutoffDoesNotDependOnTheZoneOfTheJvm(String zone) {
    TimeZone previous = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone(zone));
    DateTimeUtils.resetCalendar();
    try {
      String database =
          "idms-audit-retention-zone-" + zone.replace('/', '-').toLowerCase(Locale.ROOT);
      try (ConfigurableApplicationContext application =
          AuditRetentionTestSupport.start(
              "spring.datasource.url=" + h2Url(database),
              "spring.datasource.driver-class-name=org.h2.Driver",
              "spring.datasource.username=sa",
              "spring.datasource.password=",
              "spring.flyway.locations=classpath:db/migration",
              "intent.audit.retention.enabled=true",
              "intent.audit.retention.dry-run=false",
              "intent.audit.retention.allowed-read-days=90",
              "intent.audit.retention.governance-days=365",
              "intent.audit.retention.cron=" + AuditRetentionTestSupport.NEVER_FIRES)) {
        JdbcTemplate jdbc = application.getBean(JdbcTemplate.class);
        IdMsAuditRepository repository = application.getBean(IdMsAuditRepository.class);
        AuditRetentionJob job = application.getBean(AuditRetentionJob.class);
        Duration hour = Duration.ofHours(1);
        seed(repository, jdbc, GET, "ALLOW", days(90).plus(hour)); // an hour past 90 days: goes
        String readInside = seed(repository, jdbc, GET, "ALLOW", days(90).minus(hour));
        seed(repository, jdbc, POST, "ALLOW", days(365).plus(hour)); // an hour past 365: goes
        String stateInside = seed(repository, jdbc, POST, "ALLOW", days(365).minus(hour));

        job.run(Instant.now());

        assertThat(ids(jdbc))
            .as(
                "in JVM zone %s: the rows an hour inside their periods stay and the two an hour"
                    + " outside go, so the cutoff is not shifted by the zone offset",
                zone)
            .containsExactlyInAnyOrder(readInside, stateInside);
      }
    } finally {
      TimeZone.setDefault(previous);
      DateTimeUtils.resetCalendar();
    }
  }
}
