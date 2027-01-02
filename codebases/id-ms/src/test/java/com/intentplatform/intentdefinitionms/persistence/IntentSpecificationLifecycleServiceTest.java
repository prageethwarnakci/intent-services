package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.error.ImmutableResourceException;
import com.intentplatform.intentdefinitionms.error.InvalidLifecycleTransitionException;
import com.intentplatform.intentdefinitionms.error.ResourceNotFoundException;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.error.ValidationFailedException;
import com.intentplatform.intentdefinitionms.error.VersionConflictException;
import com.intentplatform.intentdefinitionms.security.GroupBinding;
import com.intentplatform.intentdefinitionms.security.GroupBindingGuard;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class IntentSpecificationLifecycleServiceTest {

  @Mock private IntentSpecificationRecordRepository repository;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private final IntentSpecificationWebhookEventService webhookEventService =
      mock(IntentSpecificationWebhookEventService.class);
  private final IntentSpecificationPayloadValidator payloadValidator =
      new IntentSpecificationPayloadValidator();
  private final IdMsAuditService auditService = mock(IdMsAuditService.class);
  private final IdMsMetricsService metricsService = mock(IdMsMetricsService.class);

  private IntentSpecificationLifecycleService service;

  /** A binding that sees every key and decides nothing, so these tests meet no group check. */
  private static final class SeesEveryKeyBinding implements GroupBinding {

    @Override
    public void checkCreate(String specKey) {
      // Every key is bound.
    }

    @Override
    public boolean isRowVisible(String specKey) {
      return true;
    }

    @Override
    public boolean admitWrite(
        boolean answeredBeforeRead, Supplier<? extends Collection<String>> plainKeyRead) {
      return true;
    }

    @Override
    public ListScope listScope() {
      return ListScope.UNCHECKED;
    }

    @Override
    public void noteVisibleCount(LongSupplier count) {
      // Nothing is counted.
    }
  }

  @BeforeEach
  void setUp() {
    GroupPolicy policy = GroupRulesLoader.load(Fixture.OFF.bytes());
    service =
        new IntentSpecificationLifecycleService(
            repository,
            webhookEventService,
            payloadValidator,
            auditService,
            metricsService,
            new GroupBindingGuard(new SeesEveryKeyBinding(), policy),
            objectMapper);
  }

  @Test
  void patchThatLeavesTheContentAsItWasIsStillAWriteWithANewEtagAndItsOwnAuditRecord() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            """
                        {
                          "id": "ispec-alpha",
                          "specKey": "alpha-spec",
                          "draftId": "draft-alpha",
                          "name": "Alpha Spec",
                          "lifecycleStatus": "DRAFT"
                        }
                        """,
            null,
            null);

    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    ObjectNode request = objectMapper.createObjectNode().put("name", "Alpha Spec");

    DraftUpdateOutcome outcome = service.patchDraft("draft-alpha", request, "\"etag-1\"");

    assertThat(outcome.body().path("name").asText()).isEqualTo("Alpha Spec");
    assertThat(outcome.body().path("lifecycleStatus").asText()).isEqualTo("DRAFT");
    assertThat(outcome.etag()).isNotEqualTo("etag-1").isEqualTo(record.getEtag());
    assertThat(outcome.body().path("lastUpdate").asText())
        .isEqualTo(record.getUpdatedAt().toString());
    verify(repository).findByDraftIdForUpdate("draft-alpha");
    verify(repository).save(record);
    verify(webhookEventService, never()).recordAttributeChangeEvent(any(), any(), any());
    verify(auditService)
        .recordSpecificationSuccess(
            eq("PATCH_DRAFT_SPECIFICATION"),
            eq(record),
            eq("DRAFT"),
            eq("DRAFT"),
            eq("DRAFT_SPECIFICATION_UPDATED"));
  }

  @Test
  void replaceThatLeavesTheContentAsItWasIsStillAWriteWithANewEtagAndItsOwnAuditRecord() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            """
                        {
                          "id": "ispec-alpha",
                          "specKey": "alpha-spec",
                          "draftId": "draft-alpha",
                          "name": "Alpha Spec",
                          "lifecycleStatus": "DRAFT",
                          "isBundle": false
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    ObjectNode request =
        objectMapper
            .createObjectNode()
            .put("specKey", "alpha-spec")
            .put("name", "Alpha Spec")
            .put("isBundle", false);

    DraftUpdateOutcome outcome = service.replaceDraft("draft-alpha", request, "\"etag-1\"");

    assertThat(outcome.body().path("name").asText()).isEqualTo("Alpha Spec");
    assertThat(outcome.etag()).isNotEqualTo("etag-1").isEqualTo(record.getEtag());
    assertThat(outcome.body().path("lastUpdate").asText())
        .isEqualTo(record.getUpdatedAt().toString());
    verify(repository).save(record);
    verify(webhookEventService, never()).recordAttributeChangeEvent(any(), any(), any());
    verify(auditService)
        .recordSpecificationSuccess(
            eq("REPLACE_DRAFT_SPECIFICATION"),
            eq(record),
            eq("DRAFT"),
            eq("DRAFT"),
            eq("DRAFT_SPECIFICATION_REPLACED"));
  }

  @Test
  void patchDraftUsesLockedLookupBeforeCheckingTheEtag() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-alpha\",\"name\":\"Alpha Spec\"}",
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    service.patchDraft(
        "draft-alpha",
        objectMapper.createObjectNode().put("description", "Concurrency-safe update"),
        "\"etag-1\"");

    verify(repository).findByDraftIdForUpdate("draft-alpha");
  }

  @Test
  void changedPatchPreservesServerManagedRepresentationFields() throws Exception {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            """
                        {
                          "id":"ispec-alpha",
                          "href":"/intentManagement/v5/intentSpecification/draft/draft-alpha",
                          "specKey":"alpha-spec",
                          "draftId":"draft-alpha",
                          "name":"Alpha Spec",
                          "creationDate":"2026-07-12T00:00:00Z",
                          "lifecycleStatus":"DRAFT",
                          "_links":{"self":{"href":"/intentManagement/v5/intentSpecification/draft/draft-alpha"}}
                        }
                        """,
            Instant.parse("2026-07-12T00:00:00Z"),
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    DraftUpdateOutcome outcome =
        service.patchDraft(
            "draft-alpha",
            objectMapper.createObjectNode().put("description", "Changed"),
            "\"etag-1\"");
    ObjectNode response = outcome.body();

    assertThat(outcome.changed()).isTrue();
    assertThat(response.path("id").asText()).isEqualTo("ispec-alpha");
    assertThat(response.path("href").asText()).endsWith("/draft/draft-alpha");
    assertThat(response.path("specKey").asText()).isEqualTo("alpha-spec");
    assertThat(response.path("draftId").asText()).isEqualTo("draft-alpha");
    assertThat(response.path("creationDate").asText()).isEqualTo("2026-07-12T00:00:00Z");
    assertThat(response.path("_links").path("self").path("href").asText())
        .endsWith("/draft/draft-alpha");
    assertThat(objectMapper.readTree(record.getResourceBody()).path("draftId").asText())
        .isEqualTo("draft-alpha");
  }

  @Test
  void updateDraftRejectsServerManagedFieldTampering() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-alpha\",\"name\":\"Alpha Spec\"}",
            null,
            null);

    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));

    ObjectNode request =
        objectMapper.createObjectNode().put("specKey", "alpha-spec").put("href", "/x");

    assertThatThrownBy(() -> service.replaceDraft("draft-alpha", request, "\"etag-1\""))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("server-managed fields");
  }

  private IntentSpecificationRecord alphaDraft(String body) {
    return alphaDraft("alpha-spec", body);
  }

  private IntentSpecificationRecord alphaDraft(String specKey, String body) {
    return new IntentSpecificationRecord(
        "ispec-alpha",
        specKey,
        "draft-alpha",
        null,
        SpecificationLifecycleStatus.DRAFT,
        "ispec-alpha",
        "etag-1",
        body,
        null,
        null);
  }

  @Test
  void updateDraftRefusesPreviousActiveSpecificationButStoresEtagAsSent() {
    IntentSpecificationRecord record =
        alphaDraft(
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-alpha\",\"name\":\"Alpha Spec\"}");
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));

    ObjectNode refused =
        objectMapper
            .createObjectNode()
            .put("specKey", "alpha-spec")
            .put("name", "Alpha Spec")
            .put("previousActiveSpecification", "x");
    assertThatThrownBy(() -> service.replaceDraft("draft-alpha", refused, "\"etag-1\""))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("previousActiveSpecification");

    ObjectNode kept =
        objectMapper
            .createObjectNode()
            .put("specKey", "alpha-spec")
            .put("name", "Alpha Spec")
            .put("etag", "as-sent");
    DraftUpdateOutcome outcome = service.replaceDraft("draft-alpha", kept, "\"etag-1\"");
    assertThat(outcome.body().path("etag").asText()).isEqualTo("as-sent");
  }

  @Test
  void updateDraftComparesTheSpecKeyAsSent() {
    IntentSpecificationRecord record =
        alphaDraft(
            "123",
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-alpha\",\"name\":\"Alpha Spec\"}");
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));

    ObjectNode number = objectMapper.createObjectNode().put("specKey", 123).put("name", "N");

    assertThatThrownBy(() -> service.replaceDraft("draft-alpha", number, "\"etag-1\""))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("specKey cannot be changed");
  }

  @Test
  void patchNullRemovesTheOptionalFieldsAndNestedValidForMerges() throws Exception {
    IntentSpecificationRecord record =
        alphaDraft(
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-alpha\","
                + "\"name\":\"Alpha Spec\",\"description\":\"d\",\"isBundle\":true,"
                + "\"validFor\":{\"startDateTime\":\"2020-01-01T00:00:00Z\","
                + "\"endDateTime\":\"2098-01-01T00:00:00Z\"}}");
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));

    ObjectNode request = objectMapper.createObjectNode();
    request.putNull("description");
    request.putNull("isBundle");
    request.putObject("validFor").put("endDateTime", "2099-01-01T00:00:00Z");
    DraftUpdateOutcome outcome = service.patchDraft("draft-alpha", request, "\"etag-1\"");

    assertThat(outcome.body().has("description")).isFalse();
    assertThat(outcome.body().path("isBundle").asBoolean(true)).isFalse();
    assertThat(outcome.body().path("validFor").path("startDateTime").asText())
        .isEqualTo("2020-01-01T00:00:00Z");
    assertThat(outcome.body().path("validFor").path("endDateTime").asText())
        .isEqualTo("2099-01-01T00:00:00Z");
    assertThat(objectMapper.readTree(record.getResourceBody()).has("description")).isFalse();
  }

  @Test
  void updateDraftRejectsInvalidLifecycleTransition() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-alpha\",\"name\":\"Alpha Spec\"}",
            null,
            null);

    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));

    ObjectNode request = objectMapper.createObjectNode().put("lifecycleStatus", "RETIRED");

    assertThatThrownBy(() -> service.patchDraft("draft-alpha", request, "\"etag-1\""))
        .isInstanceOf(InvalidLifecycleTransitionException.class);
  }

  @Test
  void deleteDraftRemovesTheDraftAndRecordsTheDeleteEventAndSuccessAudit() {
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            "{\"name\":\"Alpha\"}",
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(draft));

    service.deleteDraft("draft-alpha", "\"etag-1\"");

    verify(webhookEventService).recordDeleteEvent(draft);
    verify(auditService)
        .recordSpecificationSuccess(
            eq("DELETE_DRAFT_SPECIFICATION"),
            eq(draft),
            eq("DRAFT"),
            isNull(),
            eq("DRAFT_SPECIFICATION_DELETED"));
    verify(repository).delete(draft);
    verify(metricsService).recordDelete();
  }

  @Test
  void deleteDraftRejectsAnActiveSpecificationWithDeleteNotAllowedAndNoSideEffects() {
    assertDeleteIsRefusedForLifecycleStatus(SpecificationLifecycleStatus.ACTIVE);
  }

  @Test
  void deleteDraftRejectsARetiredSpecificationWithDeleteNotAllowedAndNoSideEffects() {
    assertDeleteIsRefusedForLifecycleStatus(SpecificationLifecycleStatus.RETIRED);
  }

  private void assertDeleteIsRefusedForLifecycleStatus(SpecificationLifecycleStatus status) {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            "1.0",
            status,
            "ispec-alpha",
            "etag-1",
            "{\"name\":\"Alpha\"}",
            Instant.parse("2026-07-12T00:00:00Z"),
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));

    assertThatThrownBy(() -> service.deleteDraft("draft-alpha", "\"etag-1\""))
        .isInstanceOfSatisfying(
            ImmutableResourceException.class,
            exception -> {
              assertThat(exception.getReasonCode()).isEqualTo("SPECIFICATION_DELETE_NOT_ALLOWED");
              assertThat(exception.getMessage())
                  .isEqualTo("Only DRAFT IntentSpecification resources can be deleted.");
            });

    verify(repository, never()).delete(any(IntentSpecificationRecord.class));
    verify(webhookEventService, never()).recordDeleteEvent(any());
    verify(auditService, never()).recordSpecificationSuccess(any(), any(), any(), any(), any());
    verify(metricsService, never()).recordDelete();
  }

  @Test
  void activateDraftPromotesDraftAndRetiresPreviousActiveVersion() {
    IntentSpecificationRecord previousActive =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-old",
            "v1.0.0",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-alpha",
            "old-etag",
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-old\",\"version\":\"v1.0.0\"}",
            Instant.parse("2026-07-12T00:00:00Z"),
            null);
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-new",
            "v1.0.1",
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "draft-etag",
            """
                        {
                          "id":"ispec-alpha",
                          "specKey":"alpha-spec",
                          "draftId":"draft-new",
                          "name":"Alpha Spec",
                          "specCharacteristic":[{"id":"context","name":"context"}],
                          "expressionSpecification":{"expressionLanguage":"JSON-LD","iri":"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
                          "targetEntitySchema":{"@schemaLocation":"https://ime.example.com/schema.json","schemaHash":"sha256:abcdef"},
                          "lifecycleStatus":"DRAFT"
                        }
                        """,
            null,
            null);

    when(repository.findByDraftIdForUpdate("draft-new")).thenReturn(Optional.of(draft));
    when(repository.findActivationScopeForUpdate("draft-new"))
        .thenReturn(java.util.List.of(previousActive, draft));
    when(repository.findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
            "alpha-spec", SpecificationLifecycleStatus.ACTIVE))
        .thenReturn(Optional.of(previousActive));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    ObjectNode request = objectMapper.createObjectNode().put("lifecycleStatus", "ACTIVE");

    DraftUpdateOutcome outcome = service.patchDraft("draft-new", request, "\"draft-etag\"");
    ObjectNode response = outcome.body();

    assertThat(outcome.changed()).isTrue();
    assertThat(response.path("id").asText()).isEqualTo("ispec-alpha");
    assertThat(response.path("version").asText()).isEqualTo("v1.0.1");
    assertThat(response.path("naasLifecycleStatus").asText()).isEqualTo("Active");
    assertThat(response.path("lifecycleStatus").asText()).isEqualTo("ACTIVE");
    assertThat(response.path("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/ispec-alpha?version=v1.0.1");
    assertThat(response.path("statusChangeDate").asText()).isNotBlank();
    assertThat(response.path("lastUpdate").asText()).isNotBlank();
    assertThat(response.path("previousActiveSpecification").path("id").asText())
        .isEqualTo("ispec-alpha");
    assertThat(response.path("previousActiveSpecification").path("version").asText())
        .isEqualTo("v1.0.0");
    assertThat(response.path("previousActiveSpecification").path("lifecycleStatus").asText())
        .isEqualTo("RETIRED");

    InOrder order = inOrder(repository);
    order.verify(repository).findActivationScopeForUpdate("draft-new");
    order.verify(repository).findByDraftIdForUpdate("draft-new");
    order.verify(repository).save(previousActive);
    order.verify(repository).save(draft);

    assertThat(previousActive.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.RETIRED);
    assertThat(previousActive.getRetiredAt()).isNotNull();
    assertThat(previousActive.getEtag()).startsWith("draft-old-r");

    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(draft.getVersion()).as("activation keeps the stored version").isEqualTo("v1.0.1");
    assertThat(draft.getNaasLifecycleStatus()).isEqualTo("Active");
    assertThat(draft.getActivatedAt()).isNotNull();
    assertThat(draft.getRetiredAt()).isNull();
    assertThat(draft.getEtag()).startsWith("draft-new-r");
  }

  @Test
  void activationRejectsStaleLineageWhenAnotherIdIsAlreadyActiveForSpecKey() {
    IntentSpecificationRecord active =
        new IntentSpecificationRecord(
            "ispec-new-lineage-a",
            "shared-spec",
            "draft-a",
            "2",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-new-lineage-a",
            "etag-a",
            "{\"name\":\"Active\"}",
            Instant.now(),
            null);
    IntentSpecificationRecord staleDraft =
        new IntentSpecificationRecord(
            "ispec-new-lineage-b",
            "shared-spec",
            "draft-b",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-new-lineage-b",
            "etag-b",
            """
                        {
                          "id":"ispec-new-lineage-b",
                          "specKey":"shared-spec",
                          "draftId":"draft-b",
                          "name":"Candidate",
                          "specCharacteristic":[{"id":"context","name":"context"}],
                          "expressionSpecification":{"expressionLanguage":"JSON-LD","iri":"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
                          "targetEntitySchema":{"@schemaLocation":"https://ime.example.com/schema.json"}
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-b")).thenReturn(Optional.of(staleDraft));
    when(repository.findActivationScopeForUpdate("draft-b"))
        .thenReturn(java.util.List.of(active, staleDraft));
    when(repository.findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
            "shared-spec", SpecificationLifecycleStatus.ACTIVE))
        .thenReturn(Optional.of(active));

    assertThatThrownBy(
            () ->
                service.patchDraft(
                    "draft-b",
                    objectMapper.createObjectNode().put("lifecycleStatus", "ACTIVE"),
                    "\"etag-b\""))
        .isInstanceOf(VersionConflictException.class)
        .hasMessageContaining("already ACTIVE for specKey shared-spec")
        .extracting(exception -> ((VersionConflictException) exception).getReasonCode())
        .isEqualTo("SPEC_KEY_ACTIVE_LINEAGE_CONFLICT");

    assertThat(active.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(staleDraft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    verify(repository, never()).save(any());
    verify(webhookEventService, never()).recordStatusChangeEvent(any());
  }

  /**
   * ID-AC-016, restated: no version is derived, so no limit can be passed on activation. What stays
   * is that a refused activation (here a draft of a second major while another major of the specKey
   * is ACTIVE) is refused before any write, so no status change event (and therefore no outbox row)
   * and no success audit is produced.
   */
  @Test
  // Asserts that a refused activation writes
  // nothing.
  void idAc016RefusedActivationRecordsNoStatusChangeEventAndWritesNothing() {
    String activeVersion = "v1." + "9".repeat(59) + ".0";
    assertThat(activeVersion).hasSize(IntentSpecificationRecord.VERSION_MAX_LENGTH);
    IntentSpecificationRecord active =
        new IntentSpecificationRecord(
            "ispec-limit",
            "limit-spec",
            "draft-active",
            activeVersion,
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-limit",
            "etag-active",
            "{\"name\":\"Active\"}",
            Instant.now(),
            null);
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-limit-2",
            "limit-spec",
            "draft-next",
            "v2.0.0",
            SpecificationLifecycleStatus.DRAFT,
            "ispec-limit-2",
            "etag-next",
            """
                        {
                          "id":"ispec-limit-2",
                          "specKey":"limit-spec",
                          "draftId":"draft-next",
                          "name":"Candidate",
                          "specCharacteristic":[{"id":"context","name":"context"}],
                          "expressionSpecification":{"expressionLanguage":"JSON-LD","iri":"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
                          "targetEntitySchema":{"@schemaLocation":"https://example.com/schema.json"}
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-next")).thenReturn(Optional.of(draft));
    when(repository.findActivationScopeForUpdate("draft-next"))
        .thenReturn(java.util.List.of(active, draft));
    when(repository.findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
            "limit-spec", SpecificationLifecycleStatus.ACTIVE))
        .thenReturn(Optional.of(active));

    assertThatThrownBy(
            () ->
                service.patchDraft(
                    "draft-next",
                    objectMapper.createObjectNode().put("lifecycleStatus", "ACTIVE"),
                    "\"etag-next\""))
        .isInstanceOfSatisfying(
            VersionConflictException.class,
            e ->
                assertThat(e.getReasonCode())
                    .isEqualTo(VersionConflictException.ACTIVE_LINEAGE_CONFLICT_REASON));

    verify(webhookEventService, never()).recordStatusChangeEvent(any());
    verify(repository, never()).save(any());
    verify(auditService, never()).recordSpecificationSuccess(any(), any(), any(), any(), any());
    verify(metricsService, never()).recordActivation();
    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(draft.getVersion()).isEqualTo("v2.0.0");
    assertThat(draft.getNaasLifecycleStatus()).isEqualTo("In Study");
    assertThat(active.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.ACTIVE);
    assertThat(active.getVersion()).isEqualTo(activeVersion);
  }

  // Gap 6 decision 1: lifecycleStatus ACTIVE against an ACTIVE or RETIRED record is an invalid
  // lifecycle transition (reason INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED), not the generic
  // immutable-resource conflict; an ordinary edit of the same record stays immutable.
  @Test
  void activatingAnActiveOrRetiredRecordIsAnInvalidLifecycleTransition() {
    for (SpecificationLifecycleStatus status :
        java.util.List.of(
            SpecificationLifecycleStatus.ACTIVE, SpecificationLifecycleStatus.RETIRED)) {
      IntentSpecificationRecord record = nonDraftRecord("draft-gap6-" + status, status);
      lenient()
          .when(repository.findByDraftIdForUpdate(record.getDraftId()))
          .thenReturn(Optional.of(record));
      lenient()
          .when(repository.findActivationScopeForUpdate(record.getDraftId()))
          .thenReturn(java.util.List.of(record));

      assertThatThrownBy(
              () ->
                  service.patchDraft(
                      record.getDraftId(),
                      objectMapper.createObjectNode().put("lifecycleStatus", "ACTIVE"),
                      "\"etag-gap6\""))
          .as("PATCH on " + status)
          .isInstanceOfSatisfying(
              InvalidLifecycleTransitionException.class,
              e ->
                  assertThat(e.getReasonCode())
                      .isEqualTo(
                          InvalidLifecycleTransitionException.ACTIVATION_NOT_ALLOWED_REASON));

      ObjectNode put = objectMapper.createObjectNode();
      put.put("specKey", "gap6-spec").put("name", "Gap6").put("lifecycleStatus", "ACTIVE");
      assertThatThrownBy(() -> service.replaceDraft(record.getDraftId(), put, "\"etag-gap6\""))
          .as("PUT on " + status)
          .isInstanceOfSatisfying(
              InvalidLifecycleTransitionException.class,
              e ->
                  assertThat(e.getReasonCode())
                      .isEqualTo(
                          InvalidLifecycleTransitionException.ACTIVATION_NOT_ALLOWED_REASON));
      verify(repository, never()).save(any());
    }
  }

  @Test
  void ordinaryEditOfAnActiveRecordStaysImmutableResource() {
    IntentSpecificationRecord record =
        nonDraftRecord("draft-gap6-edit", SpecificationLifecycleStatus.ACTIVE);
    when(repository.findByDraftIdForUpdate("draft-gap6-edit")).thenReturn(Optional.of(record));

    assertThatThrownBy(
            () ->
                service.patchDraft(
                    "draft-gap6-edit",
                    objectMapper.createObjectNode().put("name", "Renamed"),
                    "\"etag-gap6\""))
        .isInstanceOf(ImmutableResourceException.class);
  }

  // Gap 6 decision 2: an unknown specId is a 404, not a lifecycle conflict.
  @Test
  void retiringAnUnknownSpecIdIsResourceNotFound() {
    assertThatThrownBy(() -> service.retireActive("ispec-gap6-unknown", "\"etag\""))
        .isInstanceOf(ResourceNotFoundException.class);

    verify(repository, never()).save(any());
    verify(webhookEventService, never()).recordStatusChangeEvent(any());
  }

  // A PATCH activation carrying anything besides lifecycleStatus is a 409 lifecycle conflict
  // (INTENT_SPECIFICATION_ACTIVATION_NOT_ALLOWED) and must not change the draft.
  @Test
  void patchActivationWithFieldsOtherThanLifecycleStatusIsInvalidLifecycleTransition() {
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-gap6-patch",
            "gap6-patch",
            "draft-gap6-patch",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-gap6-patch",
            "etag-gap6",
            "{\"id\":\"ispec-gap6-patch\",\"specKey\":\"gap6-patch\",\"draftId\":\"draft-gap6-patch\","
                + "\"name\":\"Gap6\",\"lifecycleStatus\":\"DRAFT\"}",
            null,
            null);
    lenient()
        .when(repository.findByDraftIdForUpdate("draft-gap6-patch"))
        .thenReturn(Optional.of(draft));
    lenient()
        .when(repository.findActivationScopeForUpdate("draft-gap6-patch"))
        .thenReturn(java.util.List.of(draft));

    ObjectNode request = objectMapper.createObjectNode();
    request.put("lifecycleStatus", "ACTIVE").put("name", "Renamed while activating");

    assertThatThrownBy(() -> service.patchDraft("draft-gap6-patch", request, "\"etag-gap6\""))
        .isInstanceOf(InvalidLifecycleTransitionException.class);

    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    verify(repository, never()).save(any());
    verify(webhookEventService, never()).recordStatusChangeEvent(any());
  }

  // ID-AC-074: the validFor check does not run on retirement, so an ACTIVE version whose end date
  // has passed can still be retired. The stored end is in 2020, in the past on any day this runs.
  @Test
  void retiringAnActiveVersionWhoseEndDateTimeHasPassedSucceeds() throws Exception {
    IntentSpecificationRecord active =
        new IntentSpecificationRecord(
            "ispec-expired",
            "expired-spec",
            "draft-expired",
            "1.1",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-expired",
            "etag-expired",
            """
                        {
                          "id":"ispec-expired",
                          "specKey":"expired-spec",
                          "draftId":"draft-expired",
                          "version":"1.1",
                          "name":"Expired Window",
                          "validFor":{"startDateTime":"2020-01-01T00:00:00Z","endDateTime":"2020-12-31T00:00:00Z"},
                          "lifecycleStatus":"ACTIVE"
                        }
                        """,
            Instant.parse("2020-01-01T00:00:00Z"),
            null);
    when(repository.findAllBySpecIdForUpdate("ispec-expired"))
        .thenReturn(java.util.List.of(active));

    RetiredSpecification retired = service.retireActive("ispec-expired", "\"etag-expired\"");

    assertThat(retired)
        .isEqualTo(new RetiredSpecification("ispec-expired", "1.1", "draft-expired"));
    assertThat(active.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.RETIRED);
    assertThat(active.getRetiredAt()).isNotNull();
    assertThat(
            objectMapper
                .readTree(active.getResourceBody())
                .path("validFor")
                .path("endDateTime")
                .asText())
        .isEqualTo("2020-12-31T00:00:00Z");
    verify(repository).save(active);
    verify(webhookEventService).recordStatusChangeEvent(active);
    verify(metricsService).recordRetirement();
  }

  // ID-AC-074: a PATCH that does not supply validFor validates only what it sends, not the stored
  // body, so a DRAFT whose stored end date has passed can still be edited. The stored end is in
  // 2020, in the past on any day this runs.
  @Test
  void patchWithoutValidForOnADraftWhoseStoredEndDateTimeHasPassedIsUnaffected() {
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-expired-edit",
            "expired-edit-spec",
            "draft-expired-edit",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-expired-edit",
            "etag-expired-edit",
            """
                        {
                          "id":"ispec-expired-edit",
                          "specKey":"expired-edit-spec",
                          "draftId":"draft-expired-edit",
                          "name":"Expired Window",
                          "validFor":{"startDateTime":"2020-01-01T00:00:00Z","endDateTime":"2020-12-31T00:00:00Z"},
                          "lifecycleStatus":"DRAFT"
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-expired-edit")).thenReturn(Optional.of(draft));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    DraftUpdateOutcome outcome =
        service.patchDraft(
            "draft-expired-edit",
            objectMapper.createObjectNode().put("description", "Edited"),
            "\"etag-expired-edit\"");

    assertThat(outcome.changed()).isTrue();
    assertThat(outcome.body().path("description").asText()).isEqualTo("Edited");
    assertThat(outcome.body().path("validFor").path("endDateTime").asText())
        .isEqualTo("2020-12-31T00:00:00Z");
    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    verify(repository).save(draft);
  }

  // ID-AC-074: activation checks the stored draft again. A DRAFT whose end date passed while it
  // waited is refused and stays a DRAFT: nothing is saved and no status change event is written.
  // The stored end is in 2020, in the past on any day this runs.
  @Test
  void activatingADraftWhoseStoredEndDateTimeHasPassedIsRefusedAndTheDraftStaysDraft() {
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-expired-activation",
            "expired-activation-spec",
            "draft-expired-activation",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-expired-activation",
            "etag-expired-activation",
            """
                        {
                          "id":"ispec-expired-activation",
                          "specKey":"expired-activation-spec",
                          "draftId":"draft-expired-activation",
                          "name":"Expired Window",
                          "validFor":{"startDateTime":"2020-01-01T00:00:00Z","endDateTime":"2020-12-31T00:00:00Z"},
                          "specCharacteristic":[{"id":"context","name":"context"}],
                          "expressionSpecification":{"expressionLanguage":"JSON-LD","iri":"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
                          "targetEntitySchema":{"@schemaLocation":"https://ime.example.com/schema.json"},
                          "lifecycleStatus":"DRAFT"
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-expired-activation"))
        .thenReturn(Optional.of(draft));
    when(repository.findActivationScopeForUpdate("draft-expired-activation"))
        .thenReturn(java.util.List.of(draft));

    assertThatThrownBy(
            () ->
                service.patchDraft(
                    "draft-expired-activation",
                    objectMapper.createObjectNode().put("lifecycleStatus", "ACTIVE"),
                    "\"etag-expired-activation\""))
        .isInstanceOf(ValidationFailedException.class)
        .hasMessageContaining("validFor.endDateTime must not be in the past.");

    assertThat(draft.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(draft.getVersion()).isNull();
    verify(repository, never()).save(any());
    verify(webhookEventService, never()).recordStatusChangeEvent(any());
    verify(auditService, never()).recordSpecificationSuccess(any(), any(), any(), any(), any());
    verify(metricsService, never()).recordActivation();
  }

  // D2b: DraftUpdateOutcome must carry the etag computed inside the same transaction that
  // persisted the change, so the controller no longer needs a second, separately-racing
  // viewService lookup after the transaction has already committed.
  @Test
  void replaceDraftOutcomeEtagMatchesPersistedEntityEtag() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            """
                        {
                          "id": "ispec-alpha",
                          "specKey": "alpha-spec",
                          "draftId": "draft-alpha",
                          "name": "Alpha Spec",
                          "lifecycleStatus": "DRAFT"
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    ObjectNode request =
        objectMapper.createObjectNode().put("specKey", "alpha-spec").put("name", "Changed Name");

    DraftUpdateOutcome outcome = service.replaceDraft("draft-alpha", request, "\"etag-1\"");

    assertThat(outcome.changed()).isTrue();
    assertThat(outcome.etag()).isEqualTo(record.getEtag());
    assertThat(outcome.etag()).isNotEqualTo("etag-1");
  }

  @Test
  void patchDraftOutcomeEtagMatchesPersistedEntityEtag() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            """
                        {
                          "id": "ispec-alpha",
                          "specKey": "alpha-spec",
                          "draftId": "draft-alpha",
                          "name": "Alpha Spec",
                          "lifecycleStatus": "DRAFT"
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    ObjectNode request = objectMapper.createObjectNode().put("description", "Changed");

    DraftUpdateOutcome outcome = service.patchDraft("draft-alpha", request, "\"etag-1\"");

    assertThat(outcome.changed()).isTrue();
    assertThat(outcome.etag()).isEqualTo(record.getEtag());
    assertThat(outcome.etag()).isNotEqualTo("etag-1");
  }

  @Test
  void noChangePatchOutcomeEtagMatchesTheNewEntityEtag() {
    IntentSpecificationRecord record =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-alpha",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "etag-1",
            """
                        {
                          "id": "ispec-alpha",
                          "specKey": "alpha-spec",
                          "draftId": "draft-alpha",
                          "name": "Alpha Spec",
                          "lifecycleStatus": "DRAFT"
                        }
                        """,
            null,
            null);
    when(repository.findByDraftIdForUpdate("draft-alpha")).thenReturn(Optional.of(record));
    ObjectNode request = objectMapper.createObjectNode().put("name", "Alpha Spec");

    DraftUpdateOutcome outcome = service.patchDraft("draft-alpha", request, "\"etag-1\"");

    assertThat(outcome.etag()).isEqualTo(record.getEtag());
    assertThat(outcome.etag()).isNotEqualTo("etag-1");
  }

  @Test
  void activationOutcomeEtagMatchesActivatedEntityEtag() {
    IntentSpecificationRecord previousActive =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-old",
            "1.1",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-alpha",
            "old-etag",
            "{\"id\":\"ispec-alpha\",\"specKey\":\"alpha-spec\",\"draftId\":\"draft-old\",\"version\":\"1.1\"}",
            Instant.parse("2026-07-12T00:00:00Z"),
            null);
    IntentSpecificationRecord draft =
        new IntentSpecificationRecord(
            "ispec-alpha",
            "alpha-spec",
            "draft-new",
            null,
            SpecificationLifecycleStatus.DRAFT,
            "ispec-alpha",
            "draft-etag",
            """
                        {
                          "id":"ispec-alpha",
                          "specKey":"alpha-spec",
                          "draftId":"draft-new",
                          "name":"Alpha Spec",
                          "specCharacteristic":[{"id":"context","name":"context"}],
                          "expressionSpecification":{"expressionLanguage":"JSON-LD","iri":"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
                          "targetEntitySchema":{"@schemaLocation":"https://ime.example.com/schema.json","schemaHash":"sha256:abcdef"},
                          "lifecycleStatus":"DRAFT"
                        }
                        """,
            null,
            null);

    when(repository.findByDraftIdForUpdate("draft-new")).thenReturn(Optional.of(draft));
    when(repository.findActivationScopeForUpdate("draft-new"))
        .thenReturn(java.util.List.of(previousActive, draft));
    when(repository.findFirstBySpecKeyAndLifecycleStatusOrderByActivatedAtDesc(
            "alpha-spec", SpecificationLifecycleStatus.ACTIVE))
        .thenReturn(Optional.of(previousActive));
    when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

    ObjectNode request = objectMapper.createObjectNode().put("lifecycleStatus", "ACTIVE");

    DraftUpdateOutcome outcome = service.patchDraft("draft-new", request, "\"draft-etag\"");

    assertThat(outcome.changed()).isTrue();
    assertThat(outcome.etag()).isEqualTo(draft.getEtag());
    assertThat(outcome.etag()).isNotEqualTo("draft-etag");
  }

  private static IntentSpecificationRecord nonDraftRecord(
      String draftId, SpecificationLifecycleStatus status) {
    return new IntentSpecificationRecord(
        "ispec-gap6-" + draftId,
        "gap6-spec",
        draftId,
        "1.1",
        status,
        "ispec-gap6-" + draftId,
        "etag-gap6",
        "{\"name\":\"Gap6\",\"lifecycleStatus\":\"" + status + "\"}",
        Instant.now(),
        status == SpecificationLifecycleStatus.RETIRED ? Instant.now() : null);
  }
}
