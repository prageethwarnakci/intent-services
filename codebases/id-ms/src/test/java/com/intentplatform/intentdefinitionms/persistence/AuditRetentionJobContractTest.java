package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * The shape of the two classes of the purge that the other retention tests rely on (OpenSpec change
 * {@code id-ms-audit-retention}, task 3.8 and design "At most one batch at a time" and
 * "Scheduler"): the job is scheduled in UTC on the cron setting and has a package-private entry
 * point that takes the instant, as the webhook relay does; the batch is a bean whose one public
 * method runs one batch in a transaction, so it is called through its Spring proxy; and the lock
 * that stands in for the advisory lock on an embedded database is one lock of the process that a
 * test can hold. These are the seams of the other tests, so they are pinned here once, with a
 * reason a failure can name.
 */
class AuditRetentionJobContractTest {

  @Test
  @DisplayName(
      "ID-AC-051: the job runs on the cron setting, in UTC, from a public no-argument method")
  void theJobIsScheduledOnTheCronSettingInUtc() throws NoSuchMethodException {
    Method scheduled = AuditRetentionJob.class.getMethod("run");

    Scheduled schedule = scheduled.getAnnotation(Scheduled.class);
    assertThat(schedule).as("@Scheduled on run()").isNotNull();
    assertThat(schedule.cron())
        .as("the cron setting with the documented default")
        .isEqualTo("${intent.audit.retention.cron:0 15 * * * *}");
    assertThat(schedule.zone()).as("the schedule is in UTC").isEqualTo("UTC");
  }

  @Test
  @DisplayName(
      "ID-AC-051: the job has a package-private run(Instant) that the scheduled method calls")
  void theJobHasAnEntryPointThatTakesTheInstant() throws NoSuchMethodException {
    Method run = AuditRetentionJob.class.getDeclaredMethod("run", Instant.class);

    assertThat(Modifier.isPublic(run.getModifiers())).as("not public").isFalse();
    assertThat(Modifier.isPrivate(run.getModifiers())).as("not private").isFalse();
    assertThat(AnnotatedElementUtils.hasAnnotation(AuditRetentionJob.class, Component.class))
        .as("the job is a Spring bean, so @EnableScheduling finds it")
        .isTrue();
  }

  @Test
  @DisplayName(
      "ID-AC-050: the batch is a bean whose public deleteBatch method runs in a transaction")
  void theBatchIsATransactionalBean() {
    assertThat(Modifier.isPublic(AuditRetentionBatch.class.getModifiers())).isTrue();
    assertThat(Modifier.isFinal(AuditRetentionBatch.class.getModifiers()))
        .as("not final, so Spring can proxy it and a test can wrap it")
        .isFalse();
    assertThat(AnnotatedElementUtils.hasAnnotation(AuditRetentionBatch.class, Component.class))
        .as("a bean of its own, called through its proxy and not by the job itself")
        .isTrue();
    List<Method> methods =
        Arrays.stream(AuditRetentionBatch.class.getDeclaredMethods())
            .filter(method -> method.getName().equals("deleteBatch"))
            .toList();
    assertThat(methods).as("deleteBatch, one method").hasSize(1);
    Method deleteBatch = methods.get(0);
    assertThat(Modifier.isPublic(deleteBatch.getModifiers())).isTrue();
    assertThat(
            AnnotatedElementUtils.hasAnnotation(deleteBatch, Transactional.class)
                || AnnotatedElementUtils.hasAnnotation(
                    AuditRetentionBatch.class, Transactional.class))
        .as("each batch is its own transaction")
        .isTrue();
  }

  @Test
  @DisplayName(
      "ID-AC-051: the stand-in lock of an embedded database is one lock of the process, free at rest")
  void theStandInLockIsOneLockOfTheProcess() {
    assertThat(AuditRetentionBatch.PROCESS_LOCK).isNotNull();
    assertThat(AuditRetentionBatch.PROCESS_LOCK.isLocked())
        .as("nothing holds it between runs")
        .isFalse();
  }
}
