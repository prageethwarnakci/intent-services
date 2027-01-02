package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;

/** The instant of a write of a row (ID-AC-097, ID-AC-102): one instant, never behind the last. */
class IntentSpecificationRecordWriteInstantTest {

  private static IntentSpecificationRecord record() {
    return new IntentSpecificationRecord(
        "ispec-a",
        "a",
        "draft-a",
        "v1.0.0",
        SpecificationLifecycleStatus.DRAFT,
        "ispec-a",
        "draft-a",
        "{}",
        null,
        null);
  }

  @Test
  void aRowWithNoWriteYetGetsTheClockToTheMicrosecond() {
    Instant instant = record().nextWriteInstant();

    assertThat(instant).isEqualTo(instant.truncatedTo(ChronoUnit.MICROS));
    assertThat(instant).isBetween(Instant.now().minusSeconds(5), Instant.now().plusSeconds(5));
  }

  @Test
  void aRowWrittenInTheFutureGetsAnInstantAfterItsLastWrite() {
    IntentSpecificationRecord record = record();
    Instant ahead = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MICROS);
    record.stampWrite(ahead);

    assertThat(record.nextWriteInstant()).isEqualTo(ahead.plus(1, ChronoUnit.MICROS));
  }

  @Test
  void consecutiveWritesNeverRepeatAnInstant() {
    IntentSpecificationRecord record = record();
    Instant previous = record.nextWriteInstant();
    record.stampWrite(previous);
    for (int write = 0; write < 1000; write++) {
      Instant next = record.nextWriteInstant();
      assertThat(next).isAfter(previous);
      record.stampWrite(next);
      previous = next;
    }
  }

  @Test
  void theStampIsTheStoredCreatedAtAndUpdatedAtOfANewRow() {
    IntentSpecificationRecord record = record();
    Instant instant = Instant.parse("2027-01-02T03:04:05.123456Z");
    record.stampWrite(instant);
    record.prePersist();

    assertThat(record.getCreatedAt()).isEqualTo(instant);
    assertThat(record.getUpdatedAt()).isEqualTo(instant);
  }

  @Test
  void theStampIsTheUpdatedAtOfAnEditAndCreatedAtStays() {
    IntentSpecificationRecord record = record();
    Instant created = Instant.parse("2027-01-02T03:04:05.123456Z");
    record.stampWrite(created);
    record.prePersist();
    Instant edited = created.plus(7, ChronoUnit.MICROS);
    record.stampWrite(edited);
    record.preUpdate();

    assertThat(record.getCreatedAt()).isEqualTo(created);
    assertThat(record.getUpdatedAt()).isEqualTo(edited);
  }
}
