package com.intentplatform.intentdefinitionms.persistence;

import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ALLOWED_READ;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.FAILURES;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.GOVERNANCE;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PURGED;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.counter;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.days;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.h2Url;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.ids;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.lineOf;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.purgeLinesOfThread;
import static com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.seed;
import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.IntentDefinitionApplication;
import com.intentplatform.intentdefinitionms.functional.support.GroupLogCapture;
import com.intentplatform.intentdefinitionms.persistence.AuditRetentionTestSupport.PurgeLine;
import io.micrometer.core.instrument.MeterRegistry;
import java.lang.reflect.InvocationTargetException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

/**
 * Two replicas over one database (OpenSpec change {@code id-ms-audit-retention}, task 3.6;
 * capability {@code id-ms-audit-retention}, requirement "At most one purge batch runs at a time
 * across replicas", scenario "Replicas interleave between batches"; ID-AC-051).
 *
 * <p>Two whole applications run in this JVM against one private H2 database, with the same purge
 * settings: {@code batch-size} 3 and {@code max-batches} 2. The first is this test's own context;
 * the second is started by the class. They share the in-process lock that stands in for the
 * advisory lock, because that lock is one object of the JVM, as two pods share the advisory lock of
 * one database. The test pauses the first replica between its first and second batch, with that
 * batch committed and the lock released, lets the second replica run a whole run, and then lets the
 * first go on.
 *
 * <p>The pause is a wrapper that this class puts around the {@code AuditRetentionBatch} bean of the
 * first application only: after the call of {@code deleteBatch} that the test names returns (so
 * after the batch's own transaction ended) it waits for the test. Nothing else of the purge is
 * touched.
 */
@SpringBootTest(
    classes = IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-audit-retention-replicas;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.audit.retention.enabled=true",
      "intent.audit.retention.dry-run=false",
      "intent.audit.retention.allowed-read-days=90",
      "intent.audit.retention.governance-days=365",
      "intent.audit.retention.batch-size=3",
      "intent.audit.retention.max-batches=2",
      "intent.audit.retention.cron=0 0 0 31 2 *"
    })
@Import(AuditRetentionReplicasTest.PauseBetweenBatches.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditRetentionReplicasTest {

  private static final String DATABASE = "idms-audit-retention-replicas";
  private static final String GET = "GET /intentManagement/v5/intentSpecification/ispec-1";
  private static final String POST = "POST /intentManagement/v5/intentSpecification/unmatched";

  private static ConfigurableApplicationContext secondReplica;

  @Autowired private AuditRetentionJob firstJob;
  @Autowired private IdMsAuditRepository repository;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry firstMeters;

  @BeforeAll
  static void startTheSecondReplica() {
    secondReplica =
        AuditRetentionTestSupport.start(
            "spring.datasource.url=" + h2Url(DATABASE),
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.locations=classpath:db/migration",
            "intent.audit.retention.enabled=true",
            "intent.audit.retention.dry-run=false",
            "intent.audit.retention.allowed-read-days=90",
            "intent.audit.retention.governance-days=365",
            "intent.audit.retention.batch-size=3",
            "intent.audit.retention.max-batches=2",
            "intent.audit.retention.cron=" + AuditRetentionTestSupport.NEVER_FIRES);
  }

  @AfterAll
  static void stopTheSecondReplica() {
    if (secondReplica != null) {
      secondReplica.close();
    }
  }

  @Test
  @DisplayName(
      "ID-AC-051: a second replica takes the lock between two batches of a first run; both delete only expired rows, none twice, each with its own budget")
  void aSecondReplicaTakesTheLockBetweenTwoBatchesOfTheFirstRun() throws Exception {
    jdbc.update("delete from id_ms_audit");
    // Twelve expired reads, aged 100 to 111 days, and four rows that are not expired.
    List<String> expired = new ArrayList<>();
    for (int age = 100; age <= 111; age++) {
      expired.add(seed(repository, jdbc, GET, "ALLOW", days(age)));
    }
    List<String> notExpired =
        List.of(
            seed(repository, jdbc, GET, "ALLOW", days(50)),
            seed(repository, jdbc, GET, "ALLOW", days(89)),
            seed(repository, jdbc, POST, "ALLOW", days(100)),
            seed(repository, jdbc, POST, "ALLOW", days(364)));
    AuditRetentionJob secondJob = secondReplica.getBean(AuditRetentionJob.class);
    MeterRegistry secondMeters = secondReplica.getBean(MeterRegistry.class);
    double firstBefore = counter(firstMeters, PURGED, "class", ALLOWED_READ);
    double secondBefore = counter(secondMeters, PURGED, "class", ALLOWED_READ);
    String secondThread = Thread.currentThread().getName();
    ExecutorService executor =
        Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "replica-one"));

    try (GroupLogCapture logs = new GroupLogCapture()) {
      Pause.arm(1);
      Future<?> firstRun = executor.submit(() -> firstJob.run(Instant.now()));

      assertThat(Pause.paused.await(60, TimeUnit.SECONDS))
          .as("replica one committed its first batch and is paused between two batches")
          .isTrue();
      assertThat(ids(jdbc))
          .as("replica one's first batch deleted the three oldest rows and nothing else")
          .hasSize(expired.size() - 3 + notExpired.size());

      // Replica two takes the lock that replica one released and runs a whole run: two batches.
      secondJob.run(Instant.now());

      assertThat(ids(jdbc))
          .as("replica two deleted the next six, taking the lock between replica one's batches")
          .hasSize(expired.size() - 3 - 6 + notExpired.size());

      Pause.disarm();
      firstRun.get(60, TimeUnit.SECONDS);

      assertThat(ids(jdbc))
          .as("every expired row is gone, and none that was not expired")
          .containsExactlyInAnyOrderElementsOf(notExpired);
      assertThat(counter(firstMeters, PURGED, "class", ALLOWED_READ) - firstBefore)
          .as("replica one counted its two batches: 3 before the pause and 3 after")
          .isEqualTo(6.0);
      assertThat(counter(secondMeters, PURGED, "class", ALLOWED_READ) - secondBefore)
          .as("replica two counted its own two batches")
          .isEqualTo(6.0);
      assertThat(
              counter(firstMeters, PURGED, "class", ALLOWED_READ)
                  - firstBefore
                  + counter(secondMeters, PURGED, "class", ALLOWED_READ)
                  - secondBefore)
          .as("no row is counted twice: the two counters add up to the rows that were deleted")
          .isEqualTo((double) expired.size());
      assertThat(counter(firstMeters, PURGED, "class", GOVERNANCE)).isZero();
      assertThat(counter(secondMeters, PURGED, "class", GOVERNANCE)).isZero();
      assertThat(counter(firstMeters, FAILURES)).isZero();
      assertThat(counter(secondMeters, FAILURES)).isZero();

      // Each run keeps its own budget, line and counts.
      List<PurgeLine> first = purgeLinesOfThread(logs, "replica-one");
      List<PurgeLine> second = purgeLinesOfThread(logs, secondThread);
      assertThat(lineOf(first, ALLOWED_READ))
          .as("replica one ended by its own max-batches of 2")
          .isEqualTo(new PurgeLine(ALLOWED_READ, 6, 2, false));
      assertThat(lineOf(second, ALLOWED_READ))
          .as("replica two ended by its own max-batches of 2")
          .isEqualTo(new PurgeLine(ALLOWED_READ, 6, 2, false));
      assertThat(lineOf(first, GOVERNANCE).deleted()).isZero();
      assertThat(lineOf(second, GOVERNANCE).deleted()).isZero();
      assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked()).isFalse();
    } finally {
      Pause.disarm();
      executor.shutdownNow();
    }
  }

  /** The pause of the first replica between two batches, armed by the test. */
  static final class Pause {

    private static final AtomicInteger BATCHES = new AtomicInteger();
    private static volatile int pauseAfterBatch;
    static volatile CountDownLatch paused = new CountDownLatch(1);
    private static volatile CountDownLatch resume = new CountDownLatch(1);

    static void arm(int afterBatch) {
      BATCHES.set(0);
      paused = new CountDownLatch(1);
      resume = new CountDownLatch(1);
      pauseAfterBatch = afterBatch;
    }

    static void disarm() {
      pauseAfterBatch = 0;
      resume.countDown();
    }

    static void afterBatch() {
      if (BATCHES.incrementAndGet() != pauseAfterBatch) {
        return;
      }
      paused.countDown();
      try {
        if (!resume.await(60, TimeUnit.SECONDS)) {
          throw new IllegalStateException("the test did not resume the paused replica");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Replaces the {@code AuditRetentionBatch} bean of this test's application with a wrapper that
   * calls the real bean (through its Spring proxy, so its transaction applies) and then, for a call
   * of {@code deleteBatch}, gives the test the chance to pause. It is a test-only seam and changes
   * no behaviour of the purge.
   */
  @TestConfiguration(proxyBeanMethods = false)
  static class PauseBetweenBatches {

    @Bean
    static BeanPostProcessor pauseAfterEachBatch() {
      return new BeanPostProcessor() {
        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
          if (!(bean instanceof AuditRetentionBatch real)) {
            return bean;
          }
          return Mockito.mock(
              AuditRetentionBatch.class,
              invocation -> {
                Object result;
                try {
                  result = invocation.getMethod().invoke(real, invocation.getArguments());
                } catch (InvocationTargetException failure) {
                  throw failure.getCause();
                }
                if ("deleteBatch".equals(invocation.getMethod().getName())) {
                  Pause.afterBatch();
                }
                return result;
              });
        }
      };
    }
  }
}
