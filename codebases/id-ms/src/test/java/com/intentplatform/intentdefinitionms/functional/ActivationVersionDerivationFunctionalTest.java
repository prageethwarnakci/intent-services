package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows;
import com.intentplatform.intentdefinitionms.functional.support.GroupSharedIdRows.Row;
import com.intentplatform.intentdefinitionms.functional.support.LostLockTrialSupport;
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
 * Functional coverage for ID-AC-016: the official {@code IntentSpecification.version} is a
 * server-derived {@code MAJOR.MINOR} (major fixed at 1, first activation 1.1, then 1.2, 1.3, ...
 * per resolved {@code id}), never client-supplied and never duplicated under concurrency.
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
  void firstSecondAndThirdActivationsForTheSameIdGetOnePointOneOnePointTwoOnePointThree() {
    String specKey = "functional-version-sequence";

    // Each draft is created after the previous one is activated so that every activation
    // resolves to the same id (the lineage id of the ACTIVE record).
    String first = createAndActivate(specKey);
    String second = createAndActivate(specKey);
    String third = createAndActivate(specKey);

    assertThat(first).isEqualTo("1.1");
    assertThat(second).isEqualTo("1.2");
    assertThat(third).isEqualTo("1.3");
  }

  @Test
  void supersededVersionsKeepTheirMinorAndTheNextActivationContinuesCounting() {
    String specKey = "functional-version-retire-then-continue";

    createAndActivate(specKey);
    createAndActivate(specKey);

    List<IntentSpecificationRecord> records = repository.findBySpecKeyOrderByCreatedAtAsc(specKey);
    assertThat(records)
        .extracting(IntentSpecificationRecord::getVersion)
        .containsExactlyInAnyOrder("1.1", "1.2");

    assertThat(createAndActivate(specKey)).isEqualTo("1.3");
  }

  @Test
  void clientSuppliedVersionIsNeverUsedForTheActivatedVersion() {
    String specKey = "functional-version-client-supplied";
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);

    ResponseEntity<String> response = putActivation(draft, specKey, "\"version\": \"7.9\",");

    // Either the client-supplied field is rejected outright or it is ignored; in no case may the
    // activated version reflect it.
    if (response.getStatusCode() == HttpStatus.OK) {
      assertThat(readTree(response.getBody()).path("version").asText()).isEqualTo("1.1");
    } else {
      assertThat(response.getStatusCode().is4xxClientError()).isTrue();
    }
    assertThat(response.getBody()).doesNotContain("\"version\":\"7.9\"");
    assertThat(repository.findBySpecKeyOrderByCreatedAtAsc(specKey))
        .extracting(IntentSpecificationRecord::getVersion)
        .doesNotContain("7.9");
  }

  @Test
  void clientSuppliedVersionOnASecondActivationDoesNotSkipTheSequence() {
    String specKey = "functional-version-client-supplied-second";
    assertThat(createAndActivate(specKey)).isEqualTo("1.1");

    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ResponseEntity<String> response = putActivation(draft, specKey, "\"version\": \"1.9\",");

    if (response.getStatusCode() == HttpStatus.OK) {
      assertThat(readTree(response.getBody()).path("version").asText()).isEqualTo("1.2");
    } else {
      assertThat(response.getStatusCode().is4xxClientError()).isTrue();
    }
    assertThat(repository.findBySpecKeyOrderByCreatedAtAsc(specKey))
        .extracting(IntentSpecificationRecord::getVersion)
        .doesNotContain("1.9");
  }

  @Test
  void retiredOnlySpecKeyGetsANewIdAndItsLineageRestartsAtOnePointOne() {
    String specKey = "functional-version-retired-only";
    CreatedDraft draft = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ActivatedSpecification active =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), draft.draftId(), draft.etag(), specKey);
    assertThat(active.version()).isEqualTo("1.1");

    HttpEntity<Void> retire =
        withAuthAndIfMatch(FunctionalTestJwtSupport.devopsToken(), active.etag());
    ResponseEntity<String> retired =
        restTemplate.exchange(
            url(SPEC_BASE + "/" + active.specId()), HttpMethod.DELETE, retire, String.class);
    assertThat(retired.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    CreatedDraft reborn = createDraft(FunctionalTestJwtSupport.devopsToken(), specKey);
    ActivatedSpecification reactivated =
        activateDraft(
            FunctionalTestJwtSupport.devopsToken(), reborn.draftId(), reborn.etag(), specKey);

    assertThat(reactivated.specId()).isNotEqualTo(active.specId());
    assertThat(reactivated.version()).isEqualTo("1.1");
  }

  @Test
  void concurrentActivationsForTheSameIdNeverReceiveTheSameVersion() throws Exception {
    String specKey = "functional-version-concurrent";

    // Two independent drafts for a fresh specKey share one deterministic id (see
    // ActivationFunctionalTest); activate both at once.
    ResponseEntity<String> createA = createGovernedDraft(specKey, "A");
    ResponseEntity<String> createB = createGovernedDraft(specKey, "B");
    assertThat(createA.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(createB.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    assertThat(readTree(createA.getBody()).path("id").asText())
        .isEqualTo(readTree(createB.getBody()).path("id").asText());

    List<String> versions = activateConcurrently(List.of(createA, createB));

    // CR-002: both requests must succeed with exactly 1.1 and 1.2; a 409 VERSION_CONFLICT means
    // the UNIQUE(spec_id, version) backstop arbitrated the race instead of the derivation.
    assertThat(versions).containsExactlyInAnyOrder("1.1", "1.2");
    assertThat(persistedVersions(specKey)).containsExactlyInAnyOrder("1.1", "1.2");
  }

  /**
   * CR-001: rows of distinct valid specKeys that already share one resolved id (a_b and a-b both
   * slugify to "ispec-a-b") must share one version sequence when activated one after the other. The
   * API no longer makes such a pair (ID-AC-043: a new lineage never shares an id with another
   * specKey), so the drafts are seeded through the repository, as the rows of a tier that ran
   * before that rule would be; rows that exist are not rewritten, and the activation scope lock
   * covers every row that shares the resolved id or the key.
   */
  @Test
  void rowsOfSpecKeysThatAlreadyShareAnIdShareOneVersionSequenceWhenActivatedSequentially() {
    String keyA = "slug_seq_collide";
    String keyB = "slug-seq-collide";
    String sharedId = GroupSharedIdRows.newSpecId();
    Row draftA = sharedIdRows.draft(sharedId, keyA);
    Row draftB = sharedIdRows.draft(sharedId, keyB);

    ResponseEntity<String> activatedA = putActivation(draftA);
    ResponseEntity<String> activatedB = putActivation(draftB);

    assertThat(activatedA.getStatusCode())
        .as("activation response body: %s", activatedA.getBody())
        .isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedA.getBody()).path("id").asText()).isEqualTo(sharedId);
    assertThat(readTree(activatedA.getBody()).path("version").asText()).isEqualTo("1.1");
    assertThat(activatedB.getStatusCode())
        .as("activation response body: %s", activatedB.getBody())
        .isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedB.getBody()).path("id").asText())
        .as("both keys' rows are on the one id")
        .isEqualTo(sharedId);
    assertThat(readTree(activatedB.getBody()).path("version").asText()).isEqualTo("1.2");
  }

  /**
   * ID-AC-043, the new behaviour of the pair above (CR-001 restated through the API): distinct
   * valid specKeys that slugify to the same plain id (a_b and a-b) get different ids, so their
   * version sequences are independent: each starts at 1.1 and counts on its own.
   */
  @Test
  void slugCollidingSpecKeysHaveDistinctIdsAndTheirVersionSequencesAreIndependent() {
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
    assertThat(readTree(activatedA.getBody()).path("version").asText()).isEqualTo("1.1");
    assertThat(activatedB.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedB.getBody()).path("id").asText()).isEqualTo(idB);
    assertThat(readTree(activatedB.getBody()).path("version").asText())
        .as("the second key's first activation does not continue the first key's sequence")
        .isEqualTo("1.1");

    assertThat(createAndActivate(keyA)).as("second activation of the first key").isEqualTo("1.2");
    assertThat(createAndActivate(keyB)).as("second activation of the second key").isEqualTo("1.2");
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

    ResponseEntity<String> activatedB = putActivation(draftB);
    assertThat(activatedB.getStatusCode())
        .as("activation response body: %s", activatedB.getBody())
        .isEqualTo(HttpStatus.OK);
    assertThat(readTree(activatedB.getBody()).path("id").asText()).isEqualTo(resolvedId);
    assertThat(readTree(activatedB.getBody()).path("version").asText()).isEqualTo("1.2");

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
    assertThat(rowB.getVersion()).isEqualTo("1.2");
    assertThat(
            rows.stream()
                .filter(r -> resolvedId.equals(r.getSpecId()))
                .filter(r -> r.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE))
        .hasSize(1);
  }

  /**
   * CR-001 + CR-002: the same rows of two keys that already share one id (seeded, as above),
   * activated concurrently: the activation scope lock serialises them, so they get 1.1 and 1.2, and
   * the later one retires the earlier one's ACTIVE row.
   */
  @Test
  void activatingConcurrentlyOverRowsThatAlreadyShareAnIdGetsOnePointOneAndOnePointTwo()
      throws Exception {
    String keyA = "slug_con_collide";
    String keyB = "slug-con-collide";
    String sharedId = GroupSharedIdRows.newSpecId();
    Row draftA = sharedIdRows.draft(sharedId, keyA);
    Row draftB = sharedIdRows.draft(sharedId, keyB);

    List<String> versions = activateAll(List.of(putActivationOf(draftA), putActivationOf(draftB)));

    assertThat(versions).containsExactlyInAnyOrder("1.1", "1.2");
    List<String> persisted = new ArrayList<>(persistedVersions(keyA));
    persisted.addAll(persistedVersions(keyB));
    assertThat(persisted).containsExactlyInAnyOrder("1.1", "1.2");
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
   * slug-colliding specKeys have distinct ids, so activated at the same moment they do not contend
   * for one version sequence (each gets 1.1, not 1.1 and 1.2) and neither retires the other's row
   * (each id keeps its own ACTIVE row).
   */
  @Test
  void slugCollidingSpecKeysActivatedConcurrentlyEachGetOnePointOneAndNeitherRetiresTheOther()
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

    List<String> versions = activateConcurrently(List.of(createA, createB));

    assertThat(versions).containsExactly("1.1", "1.1");
    List<IntentSpecificationRecord> rowsOfA = repository.findBySpecKeyOrderByCreatedAtAsc(keyA);
    List<IntentSpecificationRecord> rowsOfB = repository.findBySpecKeyOrderByCreatedAtAsc(keyB);
    assertThat(rowsOfA).hasSize(1);
    assertThat(rowsOfB).hasSize(1);
    assertThat(rowsOfA.get(0).getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(rowsOfA.get(0).getVersion()).isEqualTo("1.1");
    assertThat(rowsOfB.get(0).getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(rowsOfB.get(0).getVersion()).isEqualTo("1.1");
    assertThat(rowsOfB.get(0).getSpecId()).isNotEqualTo(rowsOfA.get(0).getSpecId());
  }

  /**
   * CR-003: after minor 999999999 the sequence must keep counting (1.1000000000, then 1.1000000001)
   * rather than ignoring ten-digit minors and rederiving a duplicate 1.1. The version column is
   * varchar(64), so ten-digit minors are persistable.
   */
  @Test
  void minorsBeyondNineDigitsKeepIncrementingWithoutRederivingADuplicate() {
    String specKey = "functional-version-ceiling";
    String specId = "ispec-" + specKey;
    repository.save(
        new IntentSpecificationRecord(
            specId,
            specKey,
            "draft-seed-ceiling",
            "1.999999999",
            SpecificationLifecycleStatus.ACTIVE,
            specId,
            "seed-ceiling-etag",
            "{\"id\":\""
                + specId
                + "\",\"specKey\":\""
                + specKey
                + "\",\"draftId\":\"draft-seed-ceiling\",\"version\":\"1.999999999\","
                + "\"lifecycleStatus\":\"ACTIVE\"}",
            java.time.Instant.parse("2026-01-01T00:00:00Z"),
            null));

    assertThat(createAndActivate(specKey)).isEqualTo("1.1000000000");
    assertThat(createAndActivate(specKey)).isEqualTo("1.1000000001");
  }

  /**
   * CR-005: the version column is varchar(64). A highest persisted minor of 61 nines gives a
   * 63-character seed and derives 1. followed by 10^61 (62 digits), exactly 64 characters, which
   * must still persist.
   */
  @Test
  void derivedVersionOfExactlyTheColumnLimitStillPersists() {
    String specKey = "functional-version-limit-fits";
    String seedVersion = "1." + "9".repeat(61);
    seedActive(specKey, seedVersion);

    String expected = "1.1" + "0".repeat(61);
    assertThat(seedVersion).hasSize(63);
    assertThat(expected).hasSize(64);

    ResponseEntity<String> created = createGovernedDraft(specKey, "seq");
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String draftId = readTree(created.getBody()).path("draftId").asText();
    ResponseEntity<String> activated =
        patchLifecycleStatusActive(draftId, created.getHeaders().getETag());
    assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(readTree(activated.getBody()).path("version").asText()).isEqualTo(expected);

    // The successful activation records SUCCESS activation/retirement audit rows and no FAILURE.
    List<IdMsAuditRecord> audits = activationAuditRowsFor(specKey);
    assertThat(audits).extracting(IdMsAuditRecord::getOperation).contains("ACTIVATE_SPECIFICATION");
    assertThat(audits).extracting(IdMsAuditRecord::getResult).containsOnly("SUCCESS");
    assertThat(
            audits.stream()
                .filter(a -> "ACTIVATE_SPECIFICATION".equals(a.getOperation()))
                .map(IdMsAuditRecord::getVersion))
        .containsExactly(expected);
  }

  /**
   * CR-005/CR-006: a highest persisted version of 1. plus 62 nines (64 characters) would derive a
   * 65-character version that the varchar(64) column cannot hold. The activation is rejected with
   * exactly 422 VALIDATION_FAILED / VERSION_LIMIT_EXCEEDED before any activation write: the DRAFT
   * stays DRAFT, the ACTIVE stays ACTIVE, no outbox/webhook row and no success audit is written,
   * and only the standard FAILURE audit row (reason VERSION_LIMIT_EXCEEDED) is recorded.
   */
  @Test
  void derivedVersionBeyondTheColumnLimitIsRejectedWithAGovernedErrorAndChangesNothing() {
    String specKey = "functional-version-limit-overflow";
    String seedVersion = "1." + "9".repeat(62);
    assertThat(seedVersion).hasSize(64);
    seedActive(specKey, seedVersion);

    ResponseEntity<String> created = createGovernedDraft(specKey, "overflow");
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String draftId = readTree(created.getBody()).path("draftId").asText();
    int rowsBefore = repository.findBySpecKeyOrderByCreatedAtAsc(specKey).size();
    long outboxBefore = outboxRepository.count();
    assertThat(auditRowsFor(draftId)).isEmpty();

    ResponseEntity<String> response =
        patchLifecycleStatusActive(draftId, created.getHeaders().getETag());

    assertThat(response.getStatusCode().value())
        .as("activation response body: %s", response.getBody())
        .isEqualTo(422);
    assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VALIDATION_FAILED");
    assertThat(readTree(response.getBody()).path("reason").asText())
        .isEqualTo("VERSION_LIMIT_EXCEEDED");
    assertThat(readTree(response.getBody()).path("message").asText())
        .isEqualTo("The derived version would exceed 64 characters; start a new specKey lineage.");
    assertThat(response.getHeaders().getFirst("Content-Language")).isEqualTo("en-AU");
    assertThat(response.getHeaders().getFirst("X-Platform-Extension")).isEqualTo("true");
    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(response.getHeaders().getFirst("Retry-After")).isNull();

    List<IntentSpecificationRecord> rows = repository.findBySpecKeyOrderByCreatedAtAsc(specKey);
    assertThat(rows).hasSize(rowsBefore);
    IntentSpecificationRecord seeded =
        rows.stream()
            .filter(r -> seedDraftId(specKey).equals(r.getDraftId()))
            .findFirst()
            .orElseThrow();
    IntentSpecificationRecord draft =
        rows.stream().filter(r -> draftId.equals(r.getDraftId())).findFirst().orElseThrow();
    assertThat(seeded.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(seeded.getVersion()).isEqualTo(seedVersion);
    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(draft.getVersion()).isNull();

    // No outbox/webhook row was written (count is global; this class runs its tests serially).
    assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
    assertThat(
            outboxRepository.findAll().stream()
                .filter(o -> o.getPayloadBody() != null && o.getPayloadBody().contains(specKey)))
        .isEmpty();

    // Exactly one audit row for this request: the standard FAILURE row, and no SUCCESS row.
    List<IdMsAuditRecord> audits = auditRowsFor(draftId);
    assertThat(audits).hasSize(1);
    assertThat(audits.get(0).getResult()).isEqualTo("FAILURE");
    assertThat(audits.get(0).getReasonCode()).isEqualTo("VERSION_LIMIT_EXCEEDED");
    assertThat(audits).extracting(IdMsAuditRecord::getResult).doesNotContain("SUCCESS");
    assertThat(activationAuditRowsFor(specKey)).isEmpty();
  }

  /**
   * ID-AC-016: the "no outbox or webhook/event record" clause, made able to fail. The test above
   * creates no hub subscription, and outbox rows are only written for matching subscriptions, so
   * its outbox assertion would also pass if the rejected activation had emitted a status change
   * event. Here a blank-query subscription (which matches every event type) is live, and a
   * draft-create event proves it captures events before the over-limit activation is attempted.
   */
  @Test
  void derivedVersionBeyondTheColumnLimitWritesNoOutboxRowWhileASubscriptionMatchesAllEvents() {
    String specKey = "functional-version-limit-outbox";
    String seedVersion = "1." + "9".repeat(62);
    seedActive(specKey, seedVersion);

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
                    + " \"https://example.com/listener/functional-version-limit-outbox\"}"),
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
      ResponseEntity<String> created = createGovernedDraft(specKey, "outbox");
      assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
      String draftId = readTree(created.getBody()).path("draftId").asText();
      // Liveness: the create event is enqueued for the blank-query subscription.
      assertThat(outboxRepository.count()).isGreaterThan(outboxBeforeCreate);
      long outboxBefore = outboxRepository.count();

      ResponseEntity<String> response =
          patchLifecycleStatusActive(draftId, created.getHeaders().getETag());

      assertThat(response.getStatusCode().value())
          .as("activation response body: %s", response.getBody())
          .isEqualTo(422);
      assertThat(readTree(response.getBody()).path("code").asText()).isEqualTo("VALIDATION_FAILED");
      assertThat(readTree(response.getBody()).path("reason").asText())
          .isEqualTo("VERSION_LIMIT_EXCEEDED");
      assertThat(outboxRepository.count()).isEqualTo(outboxBefore);
      assertThat(
              outboxRepository.findAll().stream()
                  .filter(o -> "IntentSpecificationStatusChangeEvent".equals(o.getEventType()))
                  .filter(o -> o.getPayloadBody() != null && o.getPayloadBody().contains(specKey)))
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

  private static String seedDraftId(String specKey) {
    return "draft-seed-" + specKey;
  }

  private void seedActive(String specKey, String version) {
    String specId = "ispec-" + specKey;
    String seedDraftId = seedDraftId(specKey);
    repository.save(
        new IntentSpecificationRecord(
            specId,
            specKey,
            seedDraftId,
            version,
            SpecificationLifecycleStatus.ACTIVE,
            specId,
            "seed-limit-etag",
            "{\"id\":\""
                + specId
                + "\",\"specKey\":\""
                + specKey
                + "\",\"draftId\":\""
                + seedDraftId
                + "\",\"version\":\""
                + version
                + "\",\"lifecycleStatus\":\"ACTIVE\"}",
            java.time.Instant.parse("2026-01-01T00:00:00Z"),
            null));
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

  /** Creates a governed draft and activates it (PATCH); returns the derived version. */
  private String createAndActivate(String specKey) {
    ResponseEntity<String> created = createGovernedDraft(specKey, "seq");
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    ResponseEntity<String> activated =
        patchLifecycleStatusActive(
            readTree(created.getBody()).path("draftId").asText(), created.getHeaders().getETag());
    assertThat(activated.getStatusCode()).isEqualTo(HttpStatus.OK);
    return readTree(activated.getBody()).path("version").asText();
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
