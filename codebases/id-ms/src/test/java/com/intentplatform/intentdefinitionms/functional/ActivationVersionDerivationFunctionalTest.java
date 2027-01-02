package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows.Row;
import com.intentplatform.intentdefinitionms.functional.support.LostLockTrialSupport;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * Functional coverage for the interim activation rule of the major-track model: activation keeps
 * the {@code version} set at create (the whole version {@code v<MAJOR>.<MINOR>.<PATCH>} the author
 * sent), derives nothing, never uses a version a client sends on the activation, and never
 * duplicates a version under concurrency. A specKey whose track is fully retired restarts at the
 * next major with a new {@code naasId}.
 */
class ActivationVersionDerivationFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String HUB_BASE = SPEC_BASE + "/hub";

  @Autowired private IntentSpecificationRecordRepository repository;
  @Autowired private IdMsAuditRepository auditRepository;
  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;

  private final LostLockTrialSupport lostLockRetries = new LostLockTrialSupport();

  private GroupSharedIdRows sharedIdRows;

  @BeforeEach
  void openSharedIdRows() {
    sharedIdRows = new GroupSharedIdRows(repository);
  }

  @AfterEach
  void removeSharedIdRows() {
    sharedIdRows.deleteAll();
  }

  @Test
  // Asserts that each activation keeps the
  // version set at create.
  void eachActivationKeepsTheVersionSetAtCreate() {
    String specKey = "functional-version-sequence";

    // Each draft is created after the previous one is activated so that every activation
    // resolves to the same id (the id of the track).
    String first = createAndActivate(specKey);
    String second = createAndActivate(specKey);
    String third = createAndActivate(specKey);

    assertThat(List.of(first, second, third)).doesNotHaveDuplicates();
    assertThat(List.of(first, second, third)).allMatch(v -> v.matches("v\\d+\\.\\d+\\.\\d+"));
    assertThat(persistedVersions(specKey)).containsExactlyInAnyOrder(first, second, third);
  }

  @Test
  // Asserts that each activation keeps its
  // own stored version.
  void supersededVersionsKeepTheirOwnStoredVersion() {
    String specKey = "functional-version-retire-then-continue";

    String first = createAndActivate(specKey);
    String second = createAndActivate(specKey);

    List<IntentSpecificationRecord> records = repository.findBySpecKeyOrderByCreatedAtAsc(specKey);
    assertThat(records)
        .extracting(IntentSpecificationRecord::getVersion)
        .containsExactlyInAnyOrder(first, second);
    assertThat(records)
        .filteredOn(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.RETIRED)
        .extracting(IntentSpecificationRecord::getVersion)
        .containsExactly(first);

    String third = createAndActivate(specKey);
    assertThat(List.of(first, second, third)).doesNotHaveDuplicates();
  }

  @Test
  // Asserts that a PUT activation carrying a
  // version other than the stored one is refused and changes nothing.
  void clientSuppliedVersionIsNeverUsedForTheActivatedVersion() {
    String specKey = "functional-version-client-supplied";
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();
    long outboxBefore = outboxRepository.count();

    ResponseEntity<String> response = putActivation(draft, specKey, "\"version\": \"v7.9.0\",");

    assertRefusedAndDraftUnchanged(response, specKey, before, "v7.9.0");
    assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
  }

  @Test
  // Asserts that a client-supplied version
  // never replaces the stored one: the activation is refused and changes nothing.
  void clientSuppliedVersionOnASecondActivationDoesNotReplaceTheStoredVersion() {
    String specKey = "functional-version-client-supplied-second";
    String firstVersion = createAndActivate(specKey);

    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    IntentSpecificationRecord before = repository.findByDraftId(draft.draftId()).orElseThrow();
    assertThat(before.getVersion()).isNotEqualTo(firstVersion);
    long outboxBefore = outboxRepository.count();

    ResponseEntity<String> response = putActivation(draft, specKey, "\"version\": \"v1.9.0\",");

    assertRefusedAndDraftUnchanged(response, specKey, before, "v1.9.0");
    assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    IntentSpecificationRecord previous =
        repository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
            .filter(r -> firstVersion.equals(r.getVersion()))
            .findFirst()
            .orElseThrow();
    assertThat(previous.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
  }

  @Test
  // Asserts that a PUT activation sending the
  // same version as the stored one is accepted and keeps it.
  void clientSuppliedSameVersionOnActivationIsAcceptedAndKept() {
    String specKey = "functional-version-client-supplied-same";
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    String storedVersion = repository.findByDraftId(draft.draftId()).orElseThrow().getVersion();

    ResponseEntity<String> response =
        putActivation(draft, specKey, "\"version\": \"" + storedVersion + "\",");

    assertThat(response.getStatusCode().value())
        .as("activation response body: %s", response.getBody())
        .isEqualTo(200);
    assertThat(readTree(response.getBody()).path("version").asText()).isEqualTo(storedVersion);
    IntentSpecificationRecord after = repository.findByDraftId(draft.draftId()).orElseThrow();
    assertThat(after.getVersion()).isEqualTo(storedVersion);
    assertThat(after.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
  }

  /**
   * A PUT activation whose {@code version} differs from the stored one is a 422 VALIDATION_FAILED
   * with reason NAAS_ATTRIBUTE_NOT_ALLOWED, judged before any activation write: the draft keeps its
   * version, status, ETag and update time, and nothing carries the refused version.
   */
  private void assertRefusedAndDraftUnchanged(
      ResponseEntity<String> response,
      String specKey,
      IntentSpecificationRecord before,
      String refusedVersion) {
    assertThat(response.getStatusCode().value())
        .as("activation response body: %s", response.getBody())
        .isEqualTo(422);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("NAAS_ATTRIBUTE_NOT_ALLOWED");
    assertThat(response.getBody()).doesNotContain("\"version\":\"" + refusedVersion + "\"");

    IntentSpecificationRecord after = repository.findByDraftId(before.getDraftId()).orElseThrow();
    assertThat(after.getVersion()).isEqualTo(before.getVersion());
    assertThat(after.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(after.getEtag()).isEqualTo(before.getEtag());
    assertThat(after.getUpdatedAt()).isEqualTo(before.getUpdatedAt());
    assertThat(repository.findBySpecKeyOrderByCreatedAtAsc(specKey))
        .extracting(IntentSpecificationRecord::getVersion)
        .doesNotContain(refusedVersion);
    assertThat(rowsAfterTheCreate(before.getDraftId()))
        .extracting(IdMsAuditRecord::getResult)
        .doesNotContain("SUCCESS");
  }

  @Test
  // Asserts that a fully retired track
  // restarts at the next major with a new naasId and a new id.
  void retiredOnlySpecKeyRestartsAsANewMajorWithANewNaasIdAndANewId() {
    String specKey = "functional-version-retired-only";
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);
    IntentSpecificationRecord firstRow = repository.findByDraftId(draft.draftId()).orElseThrow();
    assertThat(active.version()).isEqualTo(firstRow.getVersion());

    HttpEntity<Void> retire =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag());
    ResponseEntity<String> retired =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, retire, String.class);
    assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    // The track is fully retired (a RETIRED row and no ACTIVE row): the old naasId is refused and
    // a create with a new naasId and the next major opens a new track with its own id.
    ResponseEntity<String> reusedNaasId =
        createWithNaas(specKey, firstRow.getNaasId(), "v2.0.0", "reused");
    assertThat(reusedNaasId.getStatusCode().value()).isEqualTo(422);
    assertThat(readTree(reusedNaasId.getBody()).path("reason").asText())
        .isEqualTo("NAAS_ID_IN_USE");

    String newNaasId = NaasFixtures.naasIdFor(specKey, 2);
    ResponseEntity<String> reborn = createWithNaas(specKey, newNaasId, "v2.0.0", "reborn");
    assertThat(reborn.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(readTree(reborn.getBody()).path("id").asText()).isNotEqualTo(active.specId());
    assertThat(readTree(reborn.getBody()).path("naasMajorVersion").asInt()).isEqualTo(2);
    ResponseEntity<String> reactivated =
        patchLifecycleStatusActive(
            readTree(reborn.getBody()).path("draftId").asText(), reborn.getHeaders().getETag());

    assertThat(reactivated.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(reactivated.getBody()).path("id").asText())
        .isEqualTo(readTree(reborn.getBody()).path("id").asText());
    assertThat(readTree(reactivated.getBody()).path("version").asText()).isEqualTo("v2.0.0");
    assertThat(readTree(reactivated.getBody()).path("naasLifecycleStatus").asText())
        .isEqualTo("Active");
  }

  @Test
  void concurrentActivationsForTheSameIdNeverReceiveTheSameVersion() throws Exception {
    String specKey = "functional-version-concurrent";

    // Two independent drafts for a fresh specKey share one track and one id (see
    // ActivationFunctionalTest); activate both at once.
    ResponseEntity<String> createA = createGovernedDraft(specKey, "A");
    ResponseEntity<String> createB = createGovernedDraft(specKey, "B");
    assertThat(createA.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(createB.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(readTree(createA.getBody()).path("id").asText())
        .isEqualTo(readTree(createB.getBody()).path("id").asText());
    String versionA = readTree(createA.getBody()).path("version").asText();
    String versionB = readTree(createB.getBody()).path("version").asText();
    assertThat(versionA).isNotEqualTo(versionB);

    List<String> versions = activateConcurrently(List.of(createA, createB));

    // Both requests succeed and keep the version set at create; a 409 VERSION_CONFLICT would mean
    // the UNIQUE(spec_id, version) backstop arbitrated the race.
    assertThat(versions).containsExactlyInAnyOrder(versionA, versionB);
    assertThat(persistedVersions(specKey)).containsExactlyInAnyOrder(versionA, versionB);
    assertThat(
            repository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
                .filter(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE))
        .as("the later activation retired the earlier one")
        .hasSize(1);
  }

  /**
   * CR-001: rows of distinct valid specKeys that already share one resolved id (a_b and a-b both
   * slugify to "ispec-a-b") activated one after the other each keep their own stored version. The
   * API no longer makes such a pair (ID-AC-043: a new lineage never shares an id with another
   * specKey), so the drafts are seeded through the repository, as the rows of a tier that ran
   * before that rule would be; rows that exist are not rewritten, and the activation scope lock
   * covers every row that shares the resolved id or the key.
   */
  @Test
  // Asserts that each row keeps its own
  // stored version.
  void rowsOfSpecKeysThatAlreadyShareAnIdKeepTheirOwnVersionWhenActivatedSequentially() {
    String keyA = "slug_seq_collide";
    String keyB = "slug-seq-collide";
    String sharedId = GroupSharedIdRows.newSpecId();
    Row draftA = sharedIdRows.draft(sharedId, keyA);
    Row draftB = sharedIdRows.draft(sharedId, keyB);
    String versionA = repository.findByDraftId(draftA.draftId()).orElseThrow().getVersion();
    String versionB = repository.findByDraftId(draftB.draftId()).orElseThrow().getVersion();
    assertThat(versionA).isNotEqualTo(versionB);

    ResponseEntity<String> activatedA = putActivation(draftA);
    ResponseEntity<String> activatedB = putActivation(draftB);

    assertThat(activatedA.getStatusCode())
        .as("activation response body: %s", activatedA.getBody())
        .isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedA.getBody()).path("id").asText()).isEqualTo(sharedId);
    assertThat(readTree(activatedA.getBody()).path("version").asText()).isEqualTo(versionA);
    assertThat(activatedB.getStatusCode())
        .as("activation response body: %s", activatedB.getBody())
        .isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedB.getBody()).path("id").asText())
        .as("both keys' rows are on the one id")
        .isEqualTo(sharedId);
    assertThat(readTree(activatedB.getBody()).path("version").asText()).isEqualTo(versionB);
  }

  /**
   * ID-AC-043, the new behaviour of the pair above (CR-001 restated through the API): distinct
   * valid specKeys that slugify to the same plain id (a_b and a-b) get different ids, so their
   * versions are independent: each activation keeps the version set at create.
   */
  @Test
  // Asserts that versions are kept per row,
  // independent per id.
  void slugCollidingSpecKeysHaveDistinctIdsAndKeepTheirOwnVersions() {
    String keyA = "slug_seq_distinct";
    String keyB = "slug-seq-distinct";

    ResponseEntity<String> createA = createGovernedDraft(keyA, "A");
    ResponseEntity<String> createB = createGovernedDraft(keyB, "B");
    assertThat(createA.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(createB.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String idA = readTree(createA.getBody()).path("id").asText();
    String idB = readTree(createB.getBody()).path("id").asText();
    assertThat(idA).isNotBlank();
    assertThat(idB).as("slug-colliding specKeys must not share an id").isNotEqualTo(idA);

    ResponseEntity<String> activatedA =
        patchLifecycleStatusActive(
            readTree(createA.getBody()).path("draftId").asText(), createA.getHeaders().getETag());
    ResponseEntity<String> activatedB =
        patchLifecycleStatusActive(
            readTree(createB.getBody()).path("draftId").asText(), createB.getHeaders().getETag());

    assertThat(activatedA.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedA.getBody()).path("id").asText()).isEqualTo(idA);
    assertThat(readTree(activatedA.getBody()).path("version").asText())
        .isEqualTo(readTree(createA.getBody()).path("version").asText());
    assertThat(activatedB.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedB.getBody()).path("id").asText()).isEqualTo(idB);
    assertThat(readTree(activatedB.getBody()).path("version").asText())
        .as("the second key's activation does not take the first key's version")
        .isEqualTo(readTree(createB.getBody()).path("version").asText());

    // A further activation of each key keeps its own create-time version, whatever the other holds.
    assertThat(createAndActivate(keyA))
        .isNotEqualTo(readTree(createA.getBody()).path("version").asText());
    assertThat(createAndActivate(keyB))
        .isNotEqualTo(readTree(createB.getBody()).path("version").asText());
  }

  /**
   * Spec 3.2/3.11: one ACTIVE row per resolved id. When rows of distinct specKeys already share a
   * resolved id (seeded through the repository, because ID-AC-043 stops the API making such a
   * pair), activating the second key's draft must retire the first key's ACTIVE row. The new
   * behaviour, that an activation of one key never retires the row of another key, has no twin here
   * because {@code GroupUniqueId*FunctionalTest} already pins it through the API in both modes (the
   * activation by a group bound only to the second key, by {@code PUT} and by {@code PATCH}, and
   * the activation of a further draft of the colliding key).
   */
  @Test
  void activatingADraftOverRowsThatAlreadyShareAnIdRetiresThePreviousActiveRowOfTheOtherKey() {
    String keyA = "slug_ret_collide";
    String keyB = "slug-ret-collide";
    String resolvedId = GroupSharedIdRows.newSpecId();
    Row activeA = sharedIdRows.active(resolvedId, keyA);
    Row draftB = sharedIdRows.draft(resolvedId, keyB);
    String draftIdA = activeA.draftId();
    String draftIdB = draftB.draftId();
    String storedVersionB = repository.findByDraftId(draftIdB).orElseThrow().getVersion();

    ResponseEntity<String> activatedB = putActivation(draftB);
    assertThat(activatedB.getStatusCode())
        .as("activation response body: %s", activatedB.getBody())
        .isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedB.getBody()).path("id").asText()).isEqualTo(resolvedId);
    assertThat(readTree(activatedB.getBody()).path("version").asText()).isEqualTo(storedVersionB);

    List<IntentSpecificationRecord> rows = new ArrayList<>();
    rows.addAll(repository.findBySpecKeyOrderByCreatedAtAsc(keyA));
    rows.addAll(repository.findBySpecKeyOrderByCreatedAtAsc(keyB));
    IntentSpecificationRecord rowA =
        rows.stream().filter(r -> draftIdA.equals(r.getDraftId())).findFirst().orElseThrow();
    IntentSpecificationRecord rowB =
        rows.stream().filter(r -> draftIdB.equals(r.getDraftId())).findFirst().orElseThrow();

    assertThat(rowA.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.RETIRED);
    assertThat(rowA.getVersion()).isEqualTo("1.1");
    assertThat(rowB.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(rowB.getVersion()).isEqualTo(storedVersionB);
    assertThat(
            rows.stream()
                .filter(r -> resolvedId.equals(r.getSpecId()))
                .filter(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE))
        .hasSize(1);
  }

  /**
   * CR-001 + CR-002: the same rows of two keys that already share one id (seeded, as above),
   * activated concurrently: the activation scope lock serialises them, each keeps its stored
   * version, and the later one retires the earlier one's ACTIVE row.
   */
  @Test
  // Asserts that each row keeps its own
  // stored version.
  void activatingConcurrentlyOverRowsThatAlreadyShareAnIdKeepsEachStoredVersion() throws Exception {
    String keyA = "slug_con_collide";
    String keyB = "slug-con-collide";
    String sharedId = GroupSharedIdRows.newSpecId();
    Row draftA = sharedIdRows.draft(sharedId, keyA);
    Row draftB = sharedIdRows.draft(sharedId, keyB);
    String versionA = repository.findByDraftId(draftA.draftId()).orElseThrow().getVersion();
    String versionB = repository.findByDraftId(draftB.draftId()).orElseThrow().getVersion();

    List<String> versions = activateAll(List.of(putActivationOf(draftA), putActivationOf(draftB)));

    assertThat(versions).containsExactlyInAnyOrder(versionA, versionB);
    List<String> persisted = new ArrayList<>(persistedVersions(keyA));
    persisted.addAll(persistedVersions(keyB));
    assertThat(persisted).containsExactlyInAnyOrder(versionA, versionB);
    List<IntentSpecificationRecord> rowsOfTheId = new ArrayList<>();
    rowsOfTheId.addAll(repository.findBySpecKeyOrderByCreatedAtAsc(keyA));
    rowsOfTheId.addAll(repository.findBySpecKeyOrderByCreatedAtAsc(keyB));
    assertThat(rowsOfTheId).extracting(IntentSpecificationRecord::getSpecId).containsOnly(sharedId);
    assertThat(
            rowsOfTheId.stream()
                .filter(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE))
        .as("one ACTIVE row for the shared id: the later activation retired the earlier one")
        .hasSize(1);
  }

  /**
   * ID-AC-043, the new behaviour of the pair above (CR-001 + CR-002 restated through the API):
   * slug-colliding specKeys have distinct ids, so activated at the same moment each keeps the
   * version set at create and neither retires the other's row (each id keeps its own ACTIVE row).
   */
  @Test
  // Asserts that each keeps its own stored
  // version.
  void slugCollidingSpecKeysActivatedConcurrentlyEachKeepTheirVersionAndNeitherRetiresTheOther()
      throws Exception {
    String keyA = "slug_con_distinct";
    String keyB = "slug-con-distinct";

    ResponseEntity<String> createA = createGovernedDraft(keyA, "A");
    ResponseEntity<String> createB = createGovernedDraft(keyB, "B");
    assertThat(createA.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(createB.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(readTree(createB.getBody()).path("id").asText())
        .as("slug-colliding specKeys must not share an id")
        .isNotEqualTo(readTree(createA.getBody()).path("id").asText());
    String versionA = readTree(createA.getBody()).path("version").asText();
    String versionB = readTree(createB.getBody()).path("version").asText();

    List<String> versions = activateConcurrently(List.of(createA, createB));

    assertThat(versions).containsExactly(versionA, versionB);
    List<IntentSpecificationRecord> rowsOfA = repository.findBySpecKeyOrderByCreatedAtAsc(keyA);
    List<IntentSpecificationRecord> rowsOfB = repository.findBySpecKeyOrderByCreatedAtAsc(keyB);
    assertThat(rowsOfA).hasSize(1);
    assertThat(rowsOfB).hasSize(1);
    assertThat(rowsOfA.get(0).getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(rowsOfA.get(0).getVersion()).isEqualTo(versionA);
    assertThat(rowsOfB.get(0).getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(rowsOfB.get(0).getVersion()).isEqualTo(versionB);
    assertThat(rowsOfB.get(0).getSpecId()).isNotEqualTo(rowsOfA.get(0).getSpecId());
  }

  /**
   * CR-003, restated: a minor beyond nine digits is a valid part of a whole version. Activation
   * keeps it as sent; nothing is derived from it, so no duplicate can be produced. The version
   * column is varchar(64), so ten-digit minors are persistable.
   */
  @Test
  // Asserts that a minor beyond nine digits
  // is kept as sent.
  void aMinorBeyondNineDigitsIsKeptAsSentOnActivation() {
    String specKey = "functional-version-ceiling";
    ResponseEntity<String> opened = createGovernedDraft(specKey, "open");
    assertThat(opened.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String naasId = readTree(opened.getBody()).path("naasId").asText();

    ResponseEntity<String> first = createWithNaas(specKey, naasId, "v1.1000000000.0", "first");
    ResponseEntity<String> second = createWithNaas(specKey, naasId, "v1.1000000001.0", "second");
    assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);

    ResponseEntity<String> activatedFirst =
        patchLifecycleStatusActive(
            readTree(first.getBody()).path("draftId").asText(), first.getHeaders().getETag());
    ResponseEntity<String> activatedSecond =
        patchLifecycleStatusActive(
            readTree(second.getBody()).path("draftId").asText(), second.getHeaders().getETag());

    assertThat(activatedFirst.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedFirst.getBody()).path("version").asText())
        .isEqualTo("v1.1000000000.0");
    assertThat(activatedSecond.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedSecond.getBody()).path("version").asText())
        .isEqualTo("v1.1000000001.0");
    assertThat(persistedVersions(specKey))
        .containsExactlyInAnyOrder(
            readTree(opened.getBody()).path("version").asText(),
            "v1.1000000000.0",
            "v1.1000000001.0");
  }

  /**
   * CR-005, restated: the version column is varchar(64) and a whole version of exactly 64
   * characters is valid. Activation keeps it as sent and writes the success audit records with it;
   * no version is derived, so no limit can be passed on activation.
   */
  @Test
  // Asserts that a 64-character whole
  // version is kept on activation.
  void aVersionOfExactlyTheColumnLimitIsKeptOnActivation() {
    String specKey = "functional-version-limit-fits";
    ResponseEntity<String> opened = createGovernedDraft(specKey, "open");
    assertThat(opened.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String naasId = readTree(opened.getBody()).path("naasId").asText();
    String version = "v1.0.1" + "0".repeat(58);
    assertThat(version).hasSize(64);

    ResponseEntity<String> created = createWithNaas(specKey, naasId, version, "limit");
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String draftId = readTree(created.getBody()).path("draftId").asText();
    ResponseEntity<String> activated =
        patchLifecycleStatusActive(draftId, created.getHeaders().getETag());
    assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activated.getBody()).path("version").asText()).isEqualTo(version);
    assertThat(repository.findByDraftId(draftId).orElseThrow().getVersion()).isEqualTo(version);

    // The successful activation records SUCCESS activation/retirement audit rows and no FAILURE.
    List<IdMsAuditRecord> audits = activationAuditRowsFor(specKey);
    assertThat(audits).extracting(IdMsAuditRecord::getOperation).contains("ACTIVATE_SPECIFICATION");
    assertThat(audits).extracting(IdMsAuditRecord::getResult).containsOnly("SUCCESS");
    assertThat(
            audits.stream()
                .filter(a -> "ACTIVATE_SPECIFICATION".equals(a.getOperation()))
                .map(IdMsAuditRecord::getVersion))
        .containsExactly(version);
  }

  /**
   * CR-005/CR-006, restated: a version limit can no longer be passed on activation, because no
   * version is derived. What stays is that a refused activation changes nothing. A draft of a
   * second major is refused while another major of the specKey is ACTIVE (409 VERSION_CONFLICT,
   * reason SPEC_KEY_ACTIVE_LINEAGE_CONFLICT) before any activation write: the DRAFT stays DRAFT
   * with its version and its NaaS stage, the ACTIVE stays ACTIVE, no outbox/webhook row and no
   * success audit is written, and only the standard FAILURE audit row is recorded.
   */
  @Test
  // Asserts that a refused activation of a
  // second major changes nothing.
  void aRefusedActivationOfASecondMajorChangesNothing() {
    String specKey = "functional-version-refused-second-major";
    String activeVersion = createAndActivate(specKey);

    ResponseEntity<String> created =
        createWithNaas(specKey, NaasFixtures.naasIdFor(specKey, 2), "v2.0.0", "second major");
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String draftId = readTree(created.getBody()).path("draftId").asText();
    int rowsBefore = repository.findBySpecKeyOrderByCreatedAtAsc(specKey).size();
    long outboxBefore = outboxRepository.count();
    // The only row that names the draft is the success record of its create (ID-AC-122 (f)).
    assertThat(auditRowsFor(draftId))
        .extracting(IdMsAuditRecord::getOperation)
        .containsExactly("CREATE_SPECIFICATION");

    ResponseEntity<String> response =
        patchLifecycleStatusActive(draftId, created.getHeaders().getETag());

    assertThat(response.getStatusCode().value())
        .as("activation response body: %s", response.getBody())
        .isEqualTo(409);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VERSION_CONFLICT");
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("SPEC_KEY_ACTIVE_LINEAGE_CONFLICT");
    assertThat(response.getHeaders().getFirst("Content-Language")).isEqualTo("en-AU");
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(response.getHeaders().getFirst("Retry-After")).isNull();

    List<IntentSpecificationRecord> rows = repository.findBySpecKeyOrderByCreatedAtAsc(specKey);
    assertThat(rows).hasSize(rowsBefore);
    IntentSpecificationRecord active =
        rows.stream()
            .filter(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
            .findFirst()
            .orElseThrow();
    IntentSpecificationRecord draft =
        rows.stream().filter(r -> draftId.equals(r.getDraftId())).findFirst().orElseThrow();
    assertThat(active.getVersion()).isEqualTo(activeVersion);
    assertThat(active.getNaasLifecycleStatus()).isEqualTo("Active");
    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(draft.getVersion()).isEqualTo("v2.0.0");
    assertThat(draft.getNaasLifecycleStatus()).isEqualTo("In Study");

    // No outbox/webhook row was written (count is global; this class runs its tests serially).
    assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    assertThat(
            outboxRepository.findAll().stream()
                .filter(o -> o.getPayloadBody() != null && o.getPayloadBody().contains(draftId)))
        .isEmpty();

    // Exactly one audit row for this request: the standard FAILURE row, and no SUCCESS row.
    List<IdMsAuditRecord> audits = rowsAfterTheCreate(draftId);
    assertThat(audits).hasSize(1);
    assertThat(audits.get(0).getResult()).isEqualTo("FAILURE");
    assertThat(audits).extracting(IdMsAuditRecord::getResult).doesNotContain("SUCCESS");
    assertThat(audits)
        .extracting(IdMsAuditRecord::getOperation)
        .doesNotContain("ACTIVATE_SPECIFICATION");
  }

  /**
   * ID-AC-016: the "no outbox or webhook/event record" clause, made able to fail. The test above
   * creates no hub subscription, and outbox rows are only written for matching subscriptions, so
   * its outbox assertion would also pass if the refused activation had emitted a status change
   * event. Here a blank-query subscription (which matches every event type) is live, and a
   * draft-create event proves it captures events before the refused activation is attempted.
   */
  @Test
  // Asserts that a refused activation writes
  // no outbox row.
  void aRefusedActivationWritesNoOutboxRowWhileASubscriptionMatchesAllEvents() {
    String specKey = "functional-version-refused-outbox";
    createAndActivate(specKey);

    // The query is sent explicitly (blank = all supported events): the controller only issues the
    // subscription ETag when the body carries both query and callback, so this makes the POST
    // ETag the one the DELETE below needs.
    ResponseEntity<String> subscription =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                FunctionalTestJwtSupport.hubopsToken(),
                "{\"query\": \"\", \"callback\":"
                    + " \"https://example.com/listener/functional-version-refused-outbox\"}"),
            String.class);
    assertThat(subscription.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String subscriptionId = readTree(subscription.getBody()).path("id").asText();
    assertThat(readTree(subscription.getBody()).path("query").asText()).isEmpty();
    assertThat(subscription.getHeaders().getETag())
        .isEqualTo("\"subscription-" + subscriptionId + "-v1\"");
    ResponseEntity<String> cleanup = null;
    Throwable primaryFailure = null;
    Throwable cleanupFailure = null;
    try {
      long outboxBeforeCreate = outboxRepository.count();
      ResponseEntity<String> created =
          createWithNaas(specKey, NaasFixtures.naasIdFor(specKey, 2), "v2.0.0", "outbox");
      assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
      String draftId = readTree(created.getBody()).path("draftId").asText();
      // Liveness: the create event is enqueued for the blank-query subscription.
      assertThat(outboxRepository.count()).isGreaterThan(outboxBeforeCreate);
      long outboxBefore = outboxRepository.count();

      ResponseEntity<String> response =
          patchLifecycleStatusActive(draftId, created.getHeaders().getETag());

      assertThat(response.getStatusCode().value())
          .as("activation response body: %s", response.getBody())
          .isEqualTo(409);
      assertThat(readTree(response.getBody()).path("reason").asText())
          .isEqualTo("SPEC_KEY_ACTIVE_LINEAGE_CONFLICT");
      assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
      assertThat(
              outboxRepository.findAll().stream()
                  .filter(o -> "IntentSpecificationStatusChangeEvent".equals(o.getEventType()))
                  .filter(o -> o.getPayloadBody() != null && o.getPayloadBody().contains(draftId)))
          .isEmpty();
    } catch (Throwable failure) {
      primaryFailure = failure;
      throw failure;
    } finally {
      // Always remove the match-all subscription so it cannot leak into later tests.
      // TestRestTemplate returns 4xx/5xx responses rather than throwing, so only a transport
      // failure can throw here; it is attached to the test's own failure as suppressed so it can
      // never replace it, and is reported below when the test had no failure of its own.
      try {
        cleanup =
            restTemplate.exchange(
                url(HUB_BASE + "/" + subscriptionId),
                HttpMethod.DELETE,
                withAuthAndIfMatch(
                    FunctionalTestJwtSupport.hubopsToken(), subscription.getHeaders().getETag()),
                String.class);
      } catch (RuntimeException failure) {
        cleanupFailure = failure;
        if (primaryFailure != null) {
          primaryFailure.addSuppressed(failure);
        }
      }
    }
    if (cleanupFailure != null) {
      throw new AssertionError("hub subscription cleanup request failed", cleanupFailure);
    }
    assertThat(cleanup.getStatusCode())
        .as("hub subscription cleanup response: %s", cleanup.getBody())
        .isEqualTo(HttpStatus.NO_CONTENT);
  }

  /** SUCCESS audit rows an activation would write (activate + retire previous) for the specKey. */
  private List<IdMsAuditRecord> activationAuditRowsFor(String specKey) {
    return auditRepository.findAll().stream()
        .filter(a -> specKey.equals(a.getSpecKey()))
        .filter(
            a ->
                "ACTIVATE_SPECIFICATION".equals(a.getOperation())
                    || "RETIRE_PREVIOUS_ACTIVE_SPECIFICATION".equals(a.getOperation()))
        .toList();
  }

  private List<IdMsAuditRecord> auditRowsFor(String draftId) {
    return auditRepository.findAll().stream()
        .filter(a -> draftId.equals(a.getResourceId()))
        .toList();
  }

  /**
   * The rows that name the draft, without the success record of its create, which holds the draftId
   * it assigned (ID-AC-122 (f)): the rows the later requests on the draft wrote.
   */
  private List<IdMsAuditRecord> rowsAfterTheCreate(String draftId) {
    List<IdMsAuditRecord> rows = auditRowsFor(draftId);
    assertThat(rows)
        .filteredOn(a -> "CREATE_SPECIFICATION".equals(a.getOperation()))
        .as("the success record of the create of %s", draftId)
        .singleElement()
        .extracting(IdMsAuditRecord::getResult)
        .isEqualTo("SUCCESS");
    return rows.stream().filter(a -> !"CREATE_SPECIFICATION".equals(a.getOperation())).toList();
  }

  private List<String> persistedVersions(String specKey) {
    return repository.findBySpecKeyOrderByCreatedAtAsc(specKey).stream()
        .map(IntentSpecificationRecord::getVersion)
        .filter(v -> v != null)
        .toList();
  }

  /**
   * Activates the given created drafts simultaneously and returns the final versions. A lost lock
   * (H2 deadlock victim, returned as {@code 409 CONCURRENT_MODIFICATION}) rolls the activation back
   * and leaves its draft untouched, so that call is retried in place (bounded). A 500 or 503 is a
   * real defect and fails the test at once, as does any other non-200 outcome, notably a 409
   * VERSION_CONFLICT (a 409 with another reason is not a lost lock).
   */
  private List<String> activateConcurrently(List<ResponseEntity<String>> created) throws Exception {
    List<PendingActivation> pending = new ArrayList<>();
    for (ResponseEntity<String> draft : created) {
      String draftId = readTree(draft.getBody()).path("draftId").asText();
      String etag = draft.getHeaders().getETag();
      pending.add(new PendingActivation(draftId, () -> patchLifecycleStatusActive(draftId, etag)));
    }
    return activateAll(pending);
  }

  /** A draft to activate and the request that activates it (sent again after a lost lock). */
  private record PendingActivation(String draftId, Supplier<ResponseEntity<String>> send) {}

  /** As {@link #activateConcurrently}, for activations the caller has already built. */
  private List<String> activateAll(List<PendingActivation> pending) throws Exception {
    CountDownLatch ready = new CountDownLatch(pending.size());
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(pending.size());
    try {
      List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
      for (PendingActivation activation : pending) {
        Callable<ResponseEntity<String>> task =
            () -> {
              ready.countDown();
              go.await(10, TimeUnit.SECONDS);
              String label = "activation of draft " + activation.draftId();
              ResponseEntity<String> response = activation.send().get();
              for (int attempt = 0;
                  attempt < LostLockTrialSupport.MAX_ATTEMPTS
                      && lostLockRetries.lostLock(label, attempt, List.of(response));
                  attempt++) {
                Thread.sleep(1000);
                response = activation.send().get();
              }
              return response;
            };
        futures.add(pool.submit(task));
      }
      ready.await(10, TimeUnit.SECONDS);
      go.countDown();

      List<String> versions = new ArrayList<>();
      for (Future<ResponseEntity<String>> future : futures) {
        ResponseEntity<String> response = future.get(90, TimeUnit.SECONDS);
        assertThat(response.getStatusCode())
            .as("activation response body: %s", response.getBody())
            .isEqualTo(HttpStatus.OK);
        versions.add(readTree(response.getBody()).path("version").asText());
      }
      return versions;
    } finally {
      pool.shutdownNow();
    }
  }

  /**
   * Creates a governed draft and activates it (PATCH); returns the activated version, which is the
   * version the create stored.
   */
  private String createAndActivate(String specKey) {
    ResponseEntity<String> created = createGovernedDraft(specKey, "seq");
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    ResponseEntity<String> activated =
        patchLifecycleStatusActive(
            readTree(created.getBody()).path("draftId").asText(), created.getHeaders().getETag());
    assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
    String version = readTree(activated.getBody()).path("version").asText();
    assertThat(version).isEqualTo(readTree(created.getBody()).path("version").asText());
    return version;
  }

  private ResponseEntity<String> createGovernedDraft(String specKey, String label) {
    String payload =
        """
        {
          "specKey": "%s",
          "name": "Version Derivation %s",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json"
          }
        }
        """
            .formatted(specKey, label);
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.devopsToken(), payload);
    return restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
  }

  /** A governed create that names its {@code naasId} and {@code version}. */
  private ResponseEntity<String> createWithNaas(
      String specKey, String naasId, String version, String label) {
    String payload =
        """
        {
          "specKey": "%s",
          "naasId": "%s",
          "version": "%s",
          "name": "Version Derivation %s",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json"
          }
        }
        """
            .formatted(specKey, naasId, version, label);
    HttpEntity<String> request = withAuth(FunctionalTestJwtSupport.devopsToken(), payload);
    return restTemplate.exchange(url(SPEC_BASE), HttpMethod.POST, request, String.class);
  }

  private ResponseEntity<String> putActivation(
      CreatedDraft draft, String specKey, String extraFieldLine) {
    String payload =
        """
        {
          %s
          "specKey": "%s",
          "name": "Version Derivation Client Supplied",
          "lifecycleStatus": "ACTIVE",
          "specCharacteristic": [{"id": "context", "name": "context"}],
          "expressionSpecification": {
            "expressionLanguage": "JSON-LD",
            "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
          },
          "targetEntitySchema": {
            "@schemaLocation": "https://ime.example.com/schema.json",
            "schemaHash": "sha256:abcdef"
          }
        }
        """
            .formatted(extraFieldLine, specKey);
    HttpEntity<String> request =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), draft.etag(), payload);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draft.draftId()), HttpMethod.PUT, request, String.class);
  }

  /** The activation of a seeded draft by {@code PUT}, whose payload is the whole governed body. */
  private ResponseEntity<String> putActivation(Row draft) {
    return putActivation(
        new CreatedDraft(draft.draftId(), draft.specId(), draft.ifMatch()), draft.specKey(), "");
  }

  private PendingActivation putActivationOf(Row draft) {
    return new PendingActivation(draft.draftId(), () -> putActivation(draft));
  }

  private ResponseEntity<String> patchLifecycleStatusActive(String draftId, String ifMatch) {
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(FunctionalTestJwtSupport.devopsToken());
    headers.setContentType(MediaType.valueOf("application/merge-patch+json"));
    headers.set(HttpHeaders.IF_MATCH, ifMatch);
    HttpEntity<String> request = new HttpEntity<>("{\"lifecycleStatus\":\"ACTIVE\"}", headers);
    return restTemplate.exchange(
        url(SPEC_BASE + "/draft/" + draftId), HttpMethod.PATCH, request, String.class);
  }
}
