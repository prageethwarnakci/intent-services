package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.math.BigInteger;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;

/**
 * The major-track model on the entity and repository side (OpenSpec change {@code
 * feat-1770-id-ms-major-tracks}, task 1.3; ID-SL-001; ID-AC-005): {@link NaasMajorTrack}, its
 * repository and the NaaS fields of {@link IntentSpecificationRecord}.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:major-track-persistence;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MajorTrackPersistenceTest {

  @Autowired private NaasMajorTrackRepository tracks;

  @Autowired private IntentSpecificationRecordRepository specifications;

  @PersistenceContext private EntityManager entityManager;

  private static String naasId() {
    return UUID.randomUUID().toString();
  }

  private static String key() {
    return "key-" + UUID.randomUUID();
  }

  private NaasMajorTrack saved(String specKey, String naasId, long major) {
    return tracks.saveAndFlush(
        new NaasMajorTrack(
            "track-" + UUID.randomUUID(), specKey, naasId, BigInteger.valueOf(major)));
  }

  // ---- the track --------------------------------------------------------------------------------

  @Test
  @DisplayName("Track: a track is stored and read back by its naasId")
  void aTrackIsFoundByItsNaasId() {
    String specKey = key();
    String naasId = naasId();
    NaasMajorTrack track = saved(specKey, naasId, 1);

    NaasMajorTrack found = tracks.findByNaasId(naasId).orElseThrow();

    assertThat(found.getSpecId()).isEqualTo(track.getSpecId());
    assertThat(found.getSpecKey()).isEqualTo(specKey);
    assertThat(found.getNaasId()).isEqualTo(naasId);
    assertThat(found.getNaasMajorVersion()).isEqualTo(BigInteger.ONE);
    assertThat(tracks.findByNaasId(naasId())).isEmpty();
  }

  @Test
  @DisplayName("Track: the lookup by naasId for update takes a pessimistic write lock")
  @Transactional
  void theLookupByNaasIdForUpdateLocksTheRow() {
    String naasId = naasId();
    saved(key(), naasId, 1);
    entityManager.clear();

    NaasMajorTrack locked = tracks.findByNaasIdForUpdate(naasId).orElseThrow();

    assertThat(entityManager.getLockMode(locked)).isEqualTo(LockModeType.PESSIMISTIC_WRITE);
    assertThat(tracks.findByNaasIdForUpdate(naasId())).isEmpty();
  }

  @Test
  @DisplayName("Track: the lookup by specKey and major finds that major and no other")
  void aTrackIsFoundBySpecKeyAndMajor() {
    String specKey = key();
    NaasMajorTrack one = saved(specKey, naasId(), 1);
    NaasMajorTrack two = saved(specKey, naasId(), 2);
    saved(key(), naasId(), 1);

    assertThat(tracks.findBySpecKeyAndNaasMajorVersion(specKey, BigInteger.ONE))
        .map(NaasMajorTrack::getSpecId)
        .contains(one.getSpecId());
    assertThat(tracks.findBySpecKeyAndNaasMajorVersion(specKey, BigInteger.TWO))
        .map(NaasMajorTrack::getSpecId)
        .contains(two.getSpecId());
    assertThat(tracks.findBySpecKeyAndNaasMajorVersion(specKey, BigInteger.TEN)).isEmpty();
  }

  @Test
  @DisplayName(
      "Track: the highest major ever of a specKey is the largest number, not the last text")
  void theHighestMajorEverOfASpecKey() {
    String specKey = key();
    saved(specKey, naasId(), 2);
    saved(specKey, naasId(), 10);
    saved(specKey, naasId(), 9);
    saved(key(), naasId(), 99);

    assertThat(tracks.findHighestNaasMajorVersion(specKey)).contains(BigInteger.TEN);
    assertThat(tracks.findHighestNaasMajorVersion(key())).isEmpty();
  }

  @Test
  @DisplayName(
      "Track: a second track for the same naasId, or the same specKey and major, is refused")
  void theUniqueConstraintsRefuseADuplicate() {
    String specKey = key();
    String naasId = naasId();
    saved(specKey, naasId, 1);

    assertThatThrownBy(() -> saved(key(), naasId, 1))
        .as("the same naasId under another specKey")
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> saved(specKey, naasId(), 1))
        .as("the same specKey and major")
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  // ---- the NaaS fields of a definition ----------------------------------------------------------

  @Test
  @DisplayName(
      "Definition: naasId, naasMajorVersion and the version are stored; the stage is In Study")
  void aDefinitionStoresItsNaasFields() {
    String naasId = naasId();
    String draftId = "draft-" + UUID.randomUUID();
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "spec-" + UUID.randomUUID(),
            key(),
            draftId,
            "v2.0.0",
            SpecificationLifecycleStatus.DRAFT,
            null,
            null,
            "{}",
            null,
            null,
            naasId,
            BigInteger.TWO);

    specifications.saveAndFlush(record);
    entityManager.clear();
    IntentSpecificationRecord read = specifications.findByDraftId(draftId).orElseThrow();

    assertThat(read.getVersion()).isEqualTo("v2.0.0");
    assertThat(read.getNaasId()).isEqualTo(naasId);
    assertThat(read.getNaasMajorVersion()).isEqualTo(BigInteger.TWO);
    assertThat(read.getNaasLifecycleStatus()).isEqualTo("In Study");
    assertThat(read.getNaasLifecycleStatus()).isEqualTo(NaasAttributeNames.STAGE_IN_STUDY);
  }

  @Test
  @DisplayName("Definition: a row that has no version or no naasId is refused by the database")
  void aDefinitionWithoutAVersionOrNaasIdIsRefused() {
    IntentSpecificationRecord withoutVersion =
        new IntentSpecificationRecord(
            "spec-" + UUID.randomUUID(),
            key(),
            "draft-" + UUID.randomUUID(),
            null,
            SpecificationLifecycleStatus.DRAFT,
            null,
            null,
            "{}",
            null,
            null,
            naasId(),
            BigInteger.ONE);
    IntentSpecificationRecord withoutNaasId =
        new IntentSpecificationRecord(
            "spec-" + UUID.randomUUID(),
            key(),
            "draft-" + UUID.randomUUID(),
            "v1.0.0",
            SpecificationLifecycleStatus.DRAFT,
            null,
            null,
            "{}",
            null,
            null,
            null,
            BigInteger.ONE);

    assertThatThrownBy(() -> specifications.saveAndFlush(withoutVersion))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(() -> specifications.saveAndFlush(withoutNaasId))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}
