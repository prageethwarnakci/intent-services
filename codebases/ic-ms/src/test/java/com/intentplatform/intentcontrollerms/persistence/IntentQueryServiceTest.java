package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.error.ValidationFailedException;
import com.intentplatform.intentcontrollerms.persistence.IntentQueryService.IntentGetResult;
import com.intentplatform.intentcontrollerms.persistence.IntentQueryService.IntentListResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentquery;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentQueryServiceTest {

  @Autowired private IntentQueryService queryService;
  @Autowired private IntentRecordRepository intentRepository;

  private IntentRecord seedIntent(String id, IntentLifecycleStatus status, String specId) {
    IntentRecord record =
        new IntentRecord(
            id,
            status,
            false,
            "seed",
            specId,
            "{\"id\":\""
                + id
                + "\",\"name\":\"Seed Intent\",\"lifecycleStatus\":\""
                + status.externalValue()
                + "\"}");
    return intentRepository.save(record);
  }

  @Test
  void getIntentReturnsPersistedBodyAndEtag() {
    seedIntent("INT-QUERY-001", IntentLifecycleStatus.ACTIVE, "ispec-1");

    IntentGetResult result = queryService.getIntent("INT-QUERY-001", null, false);

    assertThat(result.body().path("id").asText()).isEqualTo("INT-QUERY-001");
    assertThat(result.etag()).isEqualTo("intent-INT-QUERY-001-v1");
  }

  @Test
  void getIntentThrowsResourceNotFoundForUnknownId() {
    assertThatThrownBy(() -> queryService.getIntent("INT-MISSING", null, false))
        .isInstanceOf(ResourceNotFoundException.class)
        .satisfies(
            ex ->
                assertThat(((ResourceNotFoundException) ex).getReason())
                    .isEqualTo("INTENT_NOT_FOUND"));
  }

  @Test
  void getIntentAppliesFieldsProjection() {
    seedIntent("INT-QUERY-002", IntentLifecycleStatus.ACTIVE, "ispec-1");

    IntentGetResult result = queryService.getIntent("INT-QUERY-002", "id,name", false);

    assertThat(result.body().has("id")).isTrue();
    assertThat(result.body().has("name")).isTrue();
    assertThat(result.body().has("lifecycleStatus")).isFalse();
  }

  @Test
  void getIntentServesFromCacheOnSecondCallWithoutBypass() {
    seedIntent("INT-QUERY-003", IntentLifecycleStatus.ACTIVE, "ispec-1");

    IntentGetResult first = queryService.getIntent("INT-QUERY-003", null, false);
    IntentRecord record = intentRepository.findById("INT-QUERY-003").orElseThrow();
    record.setResourceBody("{\"id\":\"INT-QUERY-003\",\"name\":\"Mutated after cache\"}");
    intentRepository.save(record);

    IntentGetResult second = queryService.getIntent("INT-QUERY-003", null, false);

    assertThat(second.body().path("name").asText()).isEqualTo(first.body().path("name").asText());
  }

  @Test
  void getIntentBypassesCacheWhenRequested() {
    seedIntent("INT-QUERY-004", IntentLifecycleStatus.ACTIVE, "ispec-1");
    queryService.getIntent("INT-QUERY-004", null, false);

    IntentRecord record = intentRepository.findById("INT-QUERY-004").orElseThrow();
    record.setResourceBody("{\"id\":\"INT-QUERY-004\",\"name\":\"Fresh after bypass\"}");
    intentRepository.save(record);

    IntentGetResult result = queryService.getIntent("INT-QUERY-004", null, true);

    assertThat(result.body().path("name").asText()).isEqualTo("Fresh after bypass");
  }

  @Test
  void getIntentReturnsTheNormalizedLifecycleFieldsNotWhateverIsBakedIntoResourceBody() {
    // CR-009: resourceBody is a snapshot that most write paths don't keep in sync with the
    // normalized entity columns (see IntentQueryService#overlayCanonicalState's javadoc). Seed a
    // record where the two disagree -- exactly what a projection event or termination leaves
    // behind -- and confirm GET reports the entity's state, not the stale body.
    IntentRecord record =
        seedIntent("INT-QUERY-STALE-001", IntentLifecycleStatus.ACKNOWLEDGED, "ispec-1");
    record.projectLifecycle(
        IntentLifecycleStatus.DEGRADED, "Latency above target.", java.time.Instant.now());
    intentRepository.save(record);

    IntentGetResult cached = queryService.getIntent("INT-QUERY-STALE-001", null, false);
    assertThat(cached.body().path("lifecycleStatus").asText()).isEqualTo("Degraded");
    assertThat(cached.body().path("statusReason").asText()).isEqualTo("Latency above target.");

    IntentGetResult bypassed = queryService.getIntent("INT-QUERY-STALE-001", null, true);
    assertThat(bypassed.body().path("lifecycleStatus").asText()).isEqualTo("Degraded");
  }

  @Test
  void listIntentsFiltersByLifecycleStatus() {
    seedIntent("INT-QUERY-LIST-001", IntentLifecycleStatus.ACTIVE, "ispec-1");
    seedIntent("INT-QUERY-LIST-002", IntentLifecycleStatus.DRAFT, "ispec-1");

    IntentListResult result = queryService.listIntents(0, 20, "Active", null, null, null, false);

    assertThat(result.items())
        .extracting(node -> node.path("id").asText())
        .contains("INT-QUERY-LIST-001");
    assertThat(result.items())
        .extracting(node -> node.path("id").asText())
        .doesNotContain("INT-QUERY-LIST-002");
  }

  @Test
  void listIntentsFiltersByIntentSpecificationId() {
    seedIntent("INT-QUERY-LIST-003", IntentLifecycleStatus.ACTIVE, "ispec-a");
    seedIntent("INT-QUERY-LIST-004", IntentLifecycleStatus.ACTIVE, "ispec-b");

    IntentListResult result = queryService.listIntents(0, 20, null, null, "ispec-a", null, false);

    assertThat(result.items())
        .extracting(node -> node.path("id").asText())
        .contains("INT-QUERY-LIST-003");
    assertThat(result.items())
        .extracting(node -> node.path("id").asText())
        .doesNotContain("INT-QUERY-LIST-004");
  }

  @Test
  void listIntentsRejectsANegativeOffset() {
    assertThatThrownBy(() -> queryService.listIntents(-1, 20, null, null, null, null, false))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("OFFSET_INVALID"));
  }

  @Test
  void listIntentsRejectsAZeroOrNegativeLimit() {
    assertThatThrownBy(() -> queryService.listIntents(0, 0, null, null, null, null, false))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("LIMIT_INVALID"));
  }

  /** IC-AC-017: an unknown lifecycleStatus is a client error, not a database outage. */
  @Test
  void listIntentsRejectsAnUnknownLifecycleStatusAsABadRequest() {
    assertThatThrownBy(
            () -> queryService.listIntents(0, 20, "NOT-A-STATUS", null, null, null, false))
        .isInstanceOf(ServiceException.class)
        .hasMessage("Unsupported lifecycleStatus filter: NOT-A-STATUS");
    assertThatThrownBy(
            () -> queryService.listIntents(0, 20, "NOT-A-STATUS", null, null, null, true))
        .isInstanceOf(ServiceException.class);
  }

  /** IC-AC-017: a padded valid value still filters (regression guard). */
  @Test
  void listIntentsStillFiltersOnAPaddedValidLifecycleStatus() {
    seedIntent("INT-QUERY-STATUS-001", IntentLifecycleStatus.ACTIVE, "ispec-status-pad");
    seedIntent("INT-QUERY-STATUS-002", IntentLifecycleStatus.DRAFT, "ispec-status-pad");

    IntentListResult result =
        queryService.listIntents(0, 20, " active ", null, "ispec-status-pad", null, true);

    assertThat(result.items())
        .extracting(node -> node.path("id").asText())
        .containsExactly("INT-QUERY-STATUS-001");
  }

  /** IC-AC-017: a blank lifecycleStatus still means no filter (regression guard). */
  @Test
  void listIntentsTreatsABlankLifecycleStatusAsNoFilter() {
    seedIntent("INT-QUERY-STATUS-003", IntentLifecycleStatus.ACTIVE, "ispec-status-blank");
    seedIntent("INT-QUERY-STATUS-004", IntentLifecycleStatus.DRAFT, "ispec-status-blank");

    IntentListResult result =
        queryService.listIntents(0, 20, "   ", null, "ispec-status-blank", null, true);

    assertThat(result.items()).hasSize(2);
  }

  /** IC-AC-018: a huge offset + limit is rejected as WINDOW_INVALID, with no overflow. */
  @Test
  void listIntentsRejectsALargeOffsetPlusLimitWithoutOverflow() {
    assertThatThrownBy(
            () ->
                queryService.listIntents(
                    1, Integer.MAX_VALUE, null, null, "ispec-none", null, true))
        .isInstanceOf(ValidationFailedException.class)
        .satisfies(
            ex ->
                assertThat(((ValidationFailedException) ex).getReason())
                    .isEqualTo("WINDOW_INVALID"));
  }

  /** IC-AC-018: the largest permitted window still answers. */
  @Test
  void listIntentsAcceptsAWindowOfExactlyTheCap() {
    IntentListResult result =
        queryService.listIntents(0, 5000, null, null, "ispec-none", null, true);

    assertThat(result.items()).isEmpty();
  }

  /** IC-AC-017: padded and un-padded spellings share one ETag, which has no whitespace. */
  @Test
  void listEtagIsTheSameForPaddedAndPlainLifecycleStatusAndHasNoWhitespace() {
    seedIntent("INT-QUERY-ETAG-001", IntentLifecycleStatus.ACTIVE, "ispec-etag");

    String padded =
        queryService.listIntents(0, 20, " Active ", null, "ispec-etag", null, true).etag();
    String plain = queryService.listIntents(0, 20, "Active", null, "ispec-etag", null, true).etag();
    String upper = queryService.listIntents(0, 20, "ACTIVE", null, "ispec-etag", null, true).etag();

    assertThat(padded).isEqualTo(plain).isEqualTo(upper);
    assertThat(plain).matches("intent-list-active-v\\d+");
  }

  /** IC-AC-017: a multi-letter status keeps its lower-cased text in the ETag. */
  @Test
  void listEtagForAPaddedInProgressStatusHasNoWhitespace() {
    String etag =
        queryService.listIntents(0, 20, " InProgress ", null, "ispec-etag", null, true).etag();

    assertThat(etag).contains("inprogress").doesNotContainPattern("\\s");
  }

  /** IC-AC-017: a null or blank status is the "all" scope. */
  @Test
  void listEtagForANullOrBlankLifecycleStatusIsTheAllScope() {
    String none = queryService.listIntents(0, 20, null, null, "ispec-etag", null, true).etag();
    String blank = queryService.listIntents(0, 20, "   ", null, "ispec-etag", null, true).etag();

    assertThat(none).matches("intent-list-all-v\\d+");
    assertThat(blank).isEqualTo(none);
  }

  @Test
  void listIntentsHonoursANonPageAlignedOffsetInsteadOfRoundingItDownToAPageBoundary() {
    seedIntent("INT-QUERY-OFFSET-001", IntentLifecycleStatus.ACTIVE, "ispec-offset");
    seedIntent("INT-QUERY-OFFSET-002", IntentLifecycleStatus.ACTIVE, "ispec-offset");
    seedIntent("INT-QUERY-OFFSET-003", IntentLifecycleStatus.ACTIVE, "ispec-offset");

    IntentListResult firstTwo =
        queryService.listIntents(0, 2, null, null, "ispec-offset", null, true);
    IntentListResult skipFirst =
        queryService.listIntents(1, 2, null, null, "ispec-offset", null, true);

    assertThat(skipFirst.items()).hasSize(2);
    assertThat(skipFirst.items().get(0).path("id").asText())
        .isEqualTo(firstTwo.items().get(1).path("id").asText());
    assertThat(skipFirst.totalCount()).isEqualTo(3);
  }

  /**
   * IC-AC-018, IC-AC-019: a non-page-aligned offset at or beyond the last record answers an empty
   * window with the real total, never an exception.
   */
  @Test
  void listIntentsWithANonPageAlignedOffsetBeyondTheRecordsReturnsAnEmptyWindowAndTheRealTotal() {
    seedIntent("INT-QUERY-EMPTY-001", IntentLifecycleStatus.ACTIVE, "ispec-empty-window");
    seedIntent("INT-QUERY-EMPTY-002", IntentLifecycleStatus.ACTIVE, "ispec-empty-window");
    seedIntent("INT-QUERY-EMPTY-003", IntentLifecycleStatus.ACTIVE, "ispec-empty-window");

    IntentListResult atEnd =
        queryService.listIntents(3, 2, null, null, "ispec-empty-window", null, true);
    IntentListResult farBeyond =
        queryService.listIntents(101, 2, null, null, "ispec-empty-window", null, true);

    assertThat(atEnd.items()).isEmpty();
    assertThat(atEnd.totalCount()).isEqualTo(3);
    assertThat(farBeyond.items()).isEmpty();
    assertThat(farBeyond.totalCount()).isEqualTo(3);
  }

  /**
   * IC-AC-018, IC-AC-019: a partial last window returns only the records that exist, with the true
   * total.
   */
  @Test
  void listIntentsWithAPartialNonPageAlignedLastWindowReturnsTheRemainingRecords() {
    seedIntent("INT-QUERY-PARTIAL-001", IntentLifecycleStatus.ACTIVE, "ispec-partial-window");
    seedIntent("INT-QUERY-PARTIAL-002", IntentLifecycleStatus.ACTIVE, "ispec-partial-window");
    seedIntent("INT-QUERY-PARTIAL-003", IntentLifecycleStatus.ACTIVE, "ispec-partial-window");

    IntentListResult all =
        queryService.listIntents(0, 5, null, null, "ispec-partial-window", null, true);
    IntentListResult partial =
        queryService.listIntents(1, 5, null, null, "ispec-partial-window", null, true);

    assertThat(partial.items()).hasSize(2);
    assertThat(partial.totalCount()).isEqualTo(3);
    assertThat(partial.items().get(0).path("id").asText())
        .isEqualTo(all.items().get(1).path("id").asText());
    assertThat(partial.items().get(1).path("id").asText())
        .isEqualTo(all.items().get(2).path("id").asText());
  }

  /** IC-AC-019: aligned and full non-aligned windows report the true total. */
  @Test
  void listIntentsWithAlignedAndFullNonAlignedWindowsReportTheTrueTotal() {
    seedIntent("INT-QUERY-FULL-001", IntentLifecycleStatus.ACTIVE, "ispec-full-window");
    seedIntent("INT-QUERY-FULL-002", IntentLifecycleStatus.ACTIVE, "ispec-full-window");
    seedIntent("INT-QUERY-FULL-003", IntentLifecycleStatus.ACTIVE, "ispec-full-window");

    IntentListResult aligned =
        queryService.listIntents(0, 2, null, null, "ispec-full-window", null, true);
    IntentListResult nonAligned =
        queryService.listIntents(1, 2, null, null, "ispec-full-window", null, true);

    assertThat(aligned.items()).hasSize(2);
    assertThat(aligned.totalCount()).isEqualTo(3);
    assertThat(nonAligned.items()).hasSize(2);
    assertThat(nonAligned.totalCount()).isEqualTo(3);
  }

  /**
   * IC-AC-018, IC-AC-019: the largest allowed non-page-aligned window (offset + limit = 5000) works
   * and still reports the true total.
   */
  @Test
  void listIntentsAtTheWindowCeilingWithANonPageAlignedOffsetReturnsAnEmptyWindow() {
    seedIntent("INT-QUERY-CEIL-001", IntentLifecycleStatus.ACTIVE, "ispec-ceiling-window");
    seedIntent("INT-QUERY-CEIL-002", IntentLifecycleStatus.ACTIVE, "ispec-ceiling-window");
    seedIntent("INT-QUERY-CEIL-003", IntentLifecycleStatus.ACTIVE, "ispec-ceiling-window");

    IntentListResult result =
        queryService.listIntents(4001, 999, null, null, "ispec-ceiling-window", null, true);

    assertThat(result.items()).isEmpty();
    assertThat(result.totalCount()).isEqualTo(3);
  }

  /** IC-AC-019: a cache hit reports the true total, not the page size. */
  @Test
  void listIntentsCacheHitReportsTheTrueTotalNotThePageSize() {
    seedIntent("INT-QUERY-CACHE-001", IntentLifecycleStatus.ACTIVE, "ispec-cache-total");
    seedIntent("INT-QUERY-CACHE-002", IntentLifecycleStatus.ACTIVE, "ispec-cache-total");
    seedIntent("INT-QUERY-CACHE-003", IntentLifecycleStatus.ACTIVE, "ispec-cache-total");

    IntentListResult uncached =
        queryService.listIntents(0, 1, null, null, "ispec-cache-total", null, false);
    IntentListResult cached =
        queryService.listIntents(0, 1, null, null, "ispec-cache-total", null, false);

    assertThat(uncached.items()).hasSize(1);
    assertThat(cached.items()).hasSize(1);
    assertThat(uncached.totalCount()).isEqualTo(3);
    assertThat(cached.totalCount()).isEqualTo(3);
  }
}
