package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icprojectionservice;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentProjectionServiceTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService submissionService;
  @Autowired private IntentProjectionService projectionService;
  @Autowired private IntentLifecycleService lifecycleService;
  @Autowired private InternalEventOutboxRecordRepository internalEventOutboxRepository;
  @Autowired private IntentQueryService queryService;
  @Autowired private IntentReportQueryService reportQueryService;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private InboxEventRecordRepository inboxEventRepository;
  @Autowired private IntentReportRecordRepository reportRepository;
  @Autowired private EventSubscriptionRecordRepository subscriptionRepository;
  @Autowired private WebhookDeliveryOutboxRecordRepository webhookOutboxRepository;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private MeterRegistry meterRegistry;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;
  @MockitoSpyBean private IntentWebhookEventService webhookEventServiceSpy;

  private ObjectNode admissionRequest() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Sydney Hospital Surgical Connection Intent");
    request.put("submit", true);
    ObjectNode intentSpecification = objectMapper.createObjectNode();
    intentSpecification.put("id", SPEC_ID);
    intentSpecification.put("specKey", "hospital-surgical-slice-spec");
    request.set("intentSpecification", intentSpecification);
    ObjectNode expression = objectMapper.createObjectNode();
    expression.put("@type", "JsonLdExpression");
    expression.put("iri", EXPRESSION_IRI);
    ObjectNode expressionValue = objectMapper.createObjectNode();
    expressionValue.set("context", objectMapper.createObjectNode());
    expression.set("expressionValue", expressionValue);
    request.set("expression", expression);
    return request;
  }

  private String createAcknowledgedIntent() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", EXPRESSION_IRI));
    ObjectNode response = submissionService.createIntent(admissionRequest());
    return response.path("id").asText();
  }

  private String eventPayload(
      String intentId, String version, String lifecycleStatus, String statusReason) {
    ObjectNode body = objectMapper.createObjectNode();
    body.put("intentId", intentId);
    body.put("intentVersion", version);
    body.put("lifecycleStatus", lifecycleStatus);
    body.put("statusReason", statusReason);
    ObjectNode envelope = objectMapper.createObjectNode();
    envelope.set("body", body);
    return envelope.toString();
  }

  @Test
  void intentRejectedEventProjectsRejectedOnIntentAndVersion() {
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentRejectedEvent",
        "evt-" + id + "-rejected-1",
        eventPayload(id, "v1", "Rejected", "Semantic validation rejected the Intent."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.REJECTED);
    assertThat(intent.getStatusReason()).isEqualTo("Semantic validation rejected the Intent.");
    assertThat(intent.getProjectedVersion()).isNull();

    IntentVersionRecord version =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(version.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.REJECTED);
  }

  @Test
  void intentRejectedEventDoesNotCreateAnIntentReport() {
    // CR-010: IntentReport is framed by the design brief as being "based on assurance truth from
    // IA MS" specifically -- a semantic rejection from II MS is a different kind of fact and must
    // not produce one.
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentRejectedEvent",
        "evt-" + id + "-rejected-no-report",
        eventPayload(id, "v1", "Rejected", "Semantic validation rejected the Intent."));

    assertThat(reportRepository.findByIntentIdOrderByCreatedAtDesc(id)).isEmpty();
  }

  @Test
  void intentAssuranceEventCreatesACuratedIntentReportVisibleThroughTheReadPath() {
    // CR-010: no producer previously wired assurance facts into IntentReport at all -- the read
    // API existed but was permanently empty. Assert both the persisted record's curated content
    // (limited to fields this service actually parses from the event, per the decision to not
    // fabricate a schema for serviceSummary/resourceSummary/targetSummary/observationSummary data
    // this service has no source for) and that the existing read path/cache surfaces it end-to-end.
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-report",
        eventPayload(id, "v1", "Active", "All observed resources are within targets."));

    List<IntentReportRecord> reports = reportRepository.findByIntentIdOrderByCreatedAtDesc(id);
    assertThat(reports).hasSize(1);

    IntentReportQueryService.IntentReportListResult listed =
        reportQueryService.listReports(id, null, false);
    assertThat(listed.items()).hasSize(1);
    ObjectNode expressionValue =
        (ObjectNode) listed.items().get(0).path("expression").path("expressionValue");
    assertThat(expressionValue.path("version").asText()).isEqualTo("v1");
    assertThat(expressionValue.path("lifecycleStatus").asText()).isEqualTo("Active");
    assertThat(expressionValue.path("statusReason").asText())
        .isEqualTo("All observed resources are within targets.");
    assertThat(expressionValue.has("reportTime")).isTrue();
    assertThat(expressionValue.has("summary")).isTrue();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-degraded-report",
        eventPayload(id, "v1", "Degraded", "Latency above target on one resource."));

    // A second assurance event must add to the audit/history trail, not replace the first report.
    assertThat(reportRepository.findByIntentIdOrderByCreatedAtDesc(id)).hasSize(2);
  }

  @Test
  void intentAssuranceEventEnqueuesAWebhookForASubscriberFilteringOnIntentReportCreateEvent() {
    // CR-016: IntentReportCreateEvent was already in the subscription vocabulary
    // (HubSubscriptionService.SUPPORTED_EVENT_TYPES) but nothing ever enqueued it -- a report was
    // persisted (CR-010) but subscribers filtering on report events never got a webhook.
    String id = createAcknowledgedIntent();
    subscriptionRepository.save(
        new EventSubscriptionRecord(
            "sub-report-e2e-001",
            "https://consumer.example.com/listener/report/events",
            "eventType=IntentReportCreateEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB));

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-report-webhook",
        eventPayload(id, "v1", "Active", "All observed resources are within targets."));

    List<WebhookDeliveryOutboxRecord> enqueued =
        webhookOutboxRepository.findAll().stream()
            .filter(record -> "IntentReportCreateEvent".equals(record.getEventType()))
            .toList();
    assertThat(enqueued).hasSize(1);
    WebhookDeliveryOutboxRecord outbox = enqueued.get(0);
    assertThat(outbox.getSubscriptionId()).isEqualTo("sub-report-e2e-001");
    assertThat(outbox.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.PENDING);
    assertThat(outbox.getPayloadBody()).contains("\"intentReport\"");
    assertThat(outbox.getPayloadBody()).contains("\"lifecycleStatus\":\"Active\"");
  }

  @Test
  void projectedRejectionIsReflectedOnTheBypassCacheGetAndThenOnThePlainGet() {
    // CR-009: only ACTIVE transitions patch resourceBody's "version" field; nothing patches
    // lifecycleStatus/statusReason/statusChangeDate there, so queryService.getIntent overlays the
    // normalized entity columns onto the parsed body on every read served from the source.
    // ADR-019 rule 3 (OpenSpec cache-refresh-at-lifecycle, task 2.4): a projection received through
    // Kafka does no cache work, so a plain read may return the earlier status until the entry ends
    // (IC-AC-010); a bypass-cache read returns the latest and refreshes the entry, and the next
    // plain read returns it too.
    String id = createAcknowledgedIntent();
    queryService.getIntent(id, null, false); // warm the cache with the pre-rejection state

    projectionService.project(
        "IntentRejectedEvent",
        "evt-" + id + "-rejected-cache-check",
        eventPayload(id, "v1", "Rejected", "Semantic validation rejected the Intent."));

    IntentQueryService.IntentGetResult stale = queryService.getIntent(id, null, false);
    assertThat(stale.body().path("lifecycleStatus").asText())
        .as("a plain read is bounded stale after a projection")
        .isEqualTo("Acknowledged");

    IntentQueryService.IntentGetResult bypassed = queryService.getIntent(id, null, true);
    assertThat(bypassed.body().path("lifecycleStatus").asText()).isEqualTo("Rejected");
    assertThat(bypassed.body().path("statusReason").asText())
        .isEqualTo("Semantic validation rejected the Intent.");

    IntentQueryService.IntentGetResult refreshed = queryService.getIntent(id, null, false);
    assertThat(refreshed.body().path("lifecycleStatus").asText())
        .as("the bypass-cache read refreshed the entry")
        .isEqualTo("Rejected");
  }

  @Test
  void intentAssuranceActiveProjectsActiveAndSetsActiveVersion() throws Exception {
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-1",
        eventPayload(id, "v1", "Active", "All observed resources are within targets."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACTIVE);
    assertThat(intent.getProjectedVersion()).isEqualTo("v1");
    assertThat(objectMapper.readTree(intent.getResourceBody()).path("version").asText())
        .isEqualTo("v1");

    IntentVersionRecord version =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(version.getVersionLifecycleStatus()).isEqualTo(IntentVersionLifecycleStatus.ACTIVE);
    assertThat(version.getActivatedAt()).isNotNull();
  }

  @Test
  void intentAssuranceDegradedKeepsActiveVersionButProjectsDegraded() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-1",
        eventPayload(id, "v1", "Active", "Active."));

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-degraded-1",
        eventPayload(id, "v1", "Degraded", "Latency above target on one resource."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.DEGRADED);
    assertThat(intent.getProjectedVersion()).isEqualTo("v1");

    IntentVersionRecord version =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(version.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.DEGRADED);
  }

  @Test
  void intentAssurancePausedProjectsPaused() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-1",
        eventPayload(id, "v1", "Active", "Active."));

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-paused-1",
        eventPayload(id, "v1", "Paused", "Paused for maintenance."));

    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.PAUSED);
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.PAUSED);
  }

  /**
   * IC-AC-008: Paused is not terminal; an Active assurance event after Paused resumes the Intent.
   */
  @Test
  void intentAssuranceActiveAfterPausedResumesActive() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-1",
        eventPayload(id, "v1", "Active", "Active."));
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-paused-1",
        eventPayload(id, "v1", "Paused", "Paused for maintenance."));
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.PAUSED);

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-resumed-1",
        eventPayload(id, "v1", "Active", "Resumed."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.ACTIVE);
    assertThat(intent.getProjectedVersion()).isEqualTo("v1");
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.ACTIVE);
  }

  /**
   * IC-AC-008 negative: IC MS has no network client, so "issues nothing to the network" is shown by
   * the Paused and resume projections emitting no internal command or event.
   */
  @Test
  void pauseAndResumeProjectionWritesNoInternalOutboxEvent() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-active-1",
        eventPayload(id, "v1", "Active", "Active."));
    long before = internalOutboxCountFor(id);
    assertThat(before).isEqualTo(1);

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-paused-1",
        eventPayload(id, "v1", "Paused", "Paused for maintenance."));
    assertThat(internalOutboxCountFor(id)).isEqualTo(before);

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-resumed-1",
        eventPayload(id, "v1", "Active", "Resumed."));
    assertThat(internalOutboxCountFor(id)).isEqualTo(before);
  }

  private long internalOutboxCountFor(String intentId) {
    return internalEventOutboxRepository.findAll().stream()
        .filter(record -> intentId.equals(record.getAggregateId()))
        .count();
  }

  /**
   * IC-AC-027: after a client DELETE the Intent is Terminated; later downstream
   * IntentAssuranceEvent and IntentRejectedEvent leave it Terminated with an unchanged ETag and
   * create no IntentReport. The events are still recorded as handled (inbox receipt).
   */
  @Test
  void downstreamEventsAfterClientTerminationDoNotChangeTheIntent() {
    String id = createAcknowledgedIntent();
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    lifecycleService.terminateIntent(id, etag);
    IntentRecord terminated = intentRepository.findById(id).orElseThrow();
    assertThat(terminated.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.TERMINATED);
    String etagAfterTermination = terminated.getEtag();
    int reportsBefore = reportRepository.findByIntentIdOrderByCreatedAtDesc(id).size();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-after-delete-active",
        eventPayload(id, "v1", "Active", "Late assurance event after client DELETE."));
    projectionService.project(
        "IntentRejectedEvent",
        "evt-" + id + "-after-delete-rejected",
        eventPayload(id, "v1", "Rejected", "Late rejection after client DELETE."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.TERMINATED);
    assertThat(intent.getEtag()).isEqualTo(etagAfterTermination);
    assertThat(reportRepository.findByIntentIdOrderByCreatedAtDesc(id)).hasSize(reportsBefore);
    assertThat(inboxEventRepository.existsByEventId("evt-" + id + "-after-delete-active")).isTrue();
    assertThat(inboxEventRepository.existsByEventId("evt-" + id + "-after-delete-rejected"))
        .isTrue();
  }

  @Test
  void intentAssuranceFailedProjectsFailed() {
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-failed-1",
        eventPayload(id, "v1", "Failed", "Apply failed."));

    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.FAILED);
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.FAILED);
  }

  @Test
  void intentAssuranceTerminatedProjectsTerminated() {
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-terminated-1",
        eventPayload(id, "v1", "Terminated", "Service terminated by assurance outcome."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.TERMINATED);
    IntentVersionRecord version =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(version.getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.TERMINATED);
    assertThat(version.getTerminatedAt()).isNotNull();
  }

  @Test
  void staleAssuranceEventForAnAlreadyTerminatedIntentIsIgnored() {
    // CR-015: a late-arriving/out-of-order event must not resurrect an Intent that has already
    // left the live lifecycle. This does not throw (unlike CR-007/008's cases): redelivering a
    // stale event can never make it valid, so it's recorded as handled (see the receipt-recorded
    // etag check below) and simply skipped, not retried.
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-terminated-1",
        eventPayload(id, "v1", "Terminated", "Service terminated by assurance outcome."));
    String etagAfterTermination = intentRepository.findById(id).orElseThrow().getEtag();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-stale-active-1",
        eventPayload(id, "v1", "Active", "Stale/out-of-order redelivery of an earlier event."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getLifecycleStatus()).isEqualTo(IntentLifecycleStatus.TERMINATED);
    assertThat(intent.getEtag()).isEqualTo(etagAfterTermination);
    assertThat(inboxEventRepository.existsByEventId("evt-" + id + "-stale-active-1")).isTrue();
  }

  @Test
  void staleAssuranceEventForAnAlreadySupersededVersionIsIgnored() {
    // CR-015: v1 is superseded to Standby when v2 becomes active (per
    // ic-ms/ic_ms_specification.md section 2.8); a late event still addressed to v1 must not pull
    // it back out of Standby.
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v1-active",
        eventPayload(id, "v1", "Active", "v1 active."));
    versionRepository.save(
        new IntentVersionRecord(
            id, "v2", IntentVersionLifecycleStatus.ACKNOWLEDGED, SPEC_ID, "{}"));
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v2-active",
        eventPayload(id, "v2", "Active", "v2 active."));
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.STANDBY);

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v1-stale-degraded",
        eventPayload(id, "v1", "Degraded", "Stale/out-of-order redelivery of an earlier event."));

    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.STANDBY);
    // The Intent-level projection (currently driven by v2, still Active) must also be unaffected
    // by a stale event about the no-longer-active v1.
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.ACTIVE);
  }

  @Test
  void staleAssuranceEventForAnAlreadyRejectedVersionIsIgnored() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentRejectedEvent",
        "evt-" + id + "-rejected-1",
        eventPayload(id, "v1", "Rejected", "Semantic validation rejected the Intent."));

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-stale-active-1",
        eventPayload(id, "v1", "Active", "Stale/out-of-order redelivery of an earlier event."));

    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.REJECTED);
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.REJECTED);
  }

  @Test
  void newerVersionBecomingActiveMovesPreviousActiveVersionToStandby() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v1-active",
        eventPayload(id, "v1", "Active", "v1 active."));
    versionRepository.save(
        new IntentVersionRecord(
            id, "v2", IntentVersionLifecycleStatus.ACKNOWLEDGED, SPEC_ID, "{}"));

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v2-active",
        eventPayload(id, "v2", "Active", "v2 active."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getProjectedVersion()).isEqualTo("v2");
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.STANDBY);
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v2")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.ACTIVE);
  }

  @Test
  void rollbackToStandbyVersionBecomingActiveMovesTheOtherVersionToStandby() {
    String id = createAcknowledgedIntent();
    versionRepository.save(
        new IntentVersionRecord(
            id, "v2", IntentVersionLifecycleStatus.ACKNOWLEDGED, SPEC_ID, "{}"));
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v2-active",
        eventPayload(id, "v2", "Active", "v2 active."));

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v1-rollback-active",
        eventPayload(id, "v1", "Active", "rollback to v1."));

    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    assertThat(intent.getProjectedVersion()).isEqualTo("v1");
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.ACTIVE);
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v2")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.STANDBY);
  }

  @Test
  void newerVersionBecomingActiveMovesRejectedPreviousVersionToTerminatedNotStandby() {
    String id = createAcknowledgedIntent();
    projectionService.project(
        "IntentRejectedEvent",
        "evt-" + id + "-v1-rejected",
        eventPayload(id, "v1", "Rejected", "v1 rejected."));
    versionRepository.save(
        new IntentVersionRecord(
            id, "v2", IntentVersionLifecycleStatus.ACKNOWLEDGED, SPEC_ID, "{}"));

    // A rejected version never became activeVersion, so simulate it having been the prior
    // pointer only for the purposes of exercising the supersede table's Rejected row.
    IntentRecord intent = intentRepository.findById(id).orElseThrow();
    intent.setProjectedVersion("v1");
    intentRepository.save(intent);

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-v2-active",
        eventPayload(id, "v2", "Active", "v2 active."));

    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.TERMINATED);
  }

  @Test
  void duplicateEventIdIsIdempotentAndDoesNotReapplyTransition() {
    String id = createAcknowledgedIntent();
    String payload = eventPayload(id, "v1", "Active", "Active.");
    projectionService.project("IntentAssuranceEvent", "evt-dup-1", payload);
    String etagAfterFirst = intentRepository.findById(id).orElseThrow().getEtag();

    projectionService.project("IntentAssuranceEvent", "evt-dup-1", payload);

    assertThat(intentRepository.findById(id).orElseThrow().getEtag()).isEqualTo(etagAfterFirst);
  }

  @Test
  void duplicateEventIdIncrementsIdempotencySkipCounter() {
    // CR-011: ic_ms/ic_ms_specification.md:2356 requires tracking idempotency skips; today
    // IntentProjectionService#project's existsByEventId short-circuit has no metric behind it.
    String id = createAcknowledgedIntent();
    String payload = eventPayload(id, "v1", "Active", "Active.");
    projectionService.project("IntentAssuranceEvent", "evt-dup-metric-1", payload);

    projectionService.project("IntentAssuranceEvent", "evt-dup-metric-1", payload);

    Counter idempotencySkipCounter = meterRegistry.find("ic_ms_idempotency_skip_count").counter();
    assertThat(idempotencySkipCounter).isNotNull();
    assertThat(idempotencySkipCounter.count()).isGreaterThanOrEqualTo(1.0);
  }

  @Test
  void unsupportedEventTypeIsIgnored() {
    String id = createAcknowledgedIntent();
    String etagBefore = intentRepository.findById(id).orElseThrow().getEtag();

    projectionService.project(
        "IntentResolvedEvent", "evt-resolved-1", eventPayload(id, "v1", "InProgress", "resolved."));

    assertThat(intentRepository.findById(id).orElseThrow().getEtag()).isEqualTo(etagBefore);
    assertThat(inboxEventRepository.existsByEventId("evt-resolved-1")).isFalse();
  }

  @Test
  void eventForUnknownIntentThrowsAndStaysRedeliverable() {
    // CR-008: a normal return here would let IntentProjectionEventListener#onMessage complete
    // successfully, which commits the Kafka offset under enable-auto-commit: false regardless of
    // whether the receipt was recorded -- so not recording the receipt (CR-007) isn't sufficient
    // on its own to keep this event eligible for redelivery. Only a thrown exception achieves that.
    // An unknown Intent can be a genuine race (e.g. the event arrived before the Intent's own
    // creation transaction committed), so it must not be silently, permanently dropped either way.
    assertThatThrownBy(
            () ->
                projectionService.project(
                    "IntentAssuranceEvent",
                    "evt-unknown-1",
                    eventPayload("INT-DOES-NOT-EXIST", "v1", "Active", "Active.")))
        .isInstanceOf(ServiceException.class);

    assertThat(inboxEventRepository.existsByEventId("evt-unknown-1")).isFalse();
  }

  @Test
  void eventMissingRequiredFieldsThrowsAndStaysRedeliverable() {
    String id = createAcknowledgedIntent();
    String payloadMissingLifecycleStatus =
        "{\"body\":{\"intentId\":\"" + id + "\",\"intentVersion\":\"v1\"}}";

    // CR-008: same rule as the unknown-Intent case above.
    assertThatThrownBy(
            () ->
                projectionService.project(
                    "IntentAssuranceEvent", "evt-missing-fields-1", payloadMissingLifecycleStatus))
        .isInstanceOf(ServiceException.class);

    assertThat(inboxEventRepository.existsByEventId("evt-missing-fields-1")).isFalse();
  }

  @Test
  void concurrentRedeliveryOfTheSameEventDoesNotDoubleFireSideEffects() throws Exception {
    String id = createAcknowledgedIntent();
    String payload = eventPayload(id, "v1", "Active", "Active.");
    String eventId = "evt-concurrent-1";
    int concurrency = 8;
    ExecutorService executor = Executors.newFixedThreadPool(concurrency);
    CountDownLatch ready = new CountDownLatch(concurrency);
    CountDownLatch start = new CountDownLatch(1);
    List<Throwable> failures = new ArrayList<>();
    int successes = 0;

    try {
      var futures =
          IntStream.range(0, concurrency)
              .<Future<?>>mapToObj(
                  ignored ->
                      executor.submit(
                          () -> {
                            ready.countDown();
                            try {
                              start.await();
                            } catch (InterruptedException interrupted) {
                              Thread.currentThread().interrupt();
                              return;
                            }
                            projectionService.project("IntentAssuranceEvent", eventId, payload);
                          }))
              .toList();
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        try {
          future.get(10, TimeUnit.SECONDS);
          successes++;
        } catch (ExecutionException executionException) {
          failures.add(executionException.getCause());
        }
      }
    } finally {
      executor.shutdown();
    }

    // Task 2 fix: concurrent redelivery of the identical eventId must apply the lifecycle
    // transition and fire the webhook event exactly once, not once per racing delivery. CR-005:
    // since the inbox receipt is no longer isolated in its own transaction, a losing delivery that
    // reaches the recordIfNew insert surfaces its race as a thrown DataIntegrityViolationException
    // instead of project() silently swallowing it -- IntentProjectionEventListener is what treats
    // that as a safe, expected duplicate-ack (see IntentProjectionEventListenerTest). Not every
    // loser is guaranteed to reach that insert, though: one that checks the top-of-method
    // existsByEventId pre-check only after the winner has already committed returns normally via
    // that fast path instead, so successes can be more than 1 under real thread-scheduling skew --
    // the invariant this test actually cares about is that every thread that DOES throw threw
    // specifically for the expected duplicate reason, and that the side effect below still only
    // fired once regardless of how many threads took which path.
    assertThat(failures)
        .allSatisfy(
            failure -> assertThat(failure).isInstanceOf(DataIntegrityViolationException.class));
    assertThat(successes + failures.size()).isEqualTo(concurrency);
    verify(webhookEventServiceSpy, times(1)).recordIntentStatusChangeEvent(any());
    IntentVersionRecord version =
        versionRepository.findByIntentIdAndVersion(id, "v1").orElseThrow();
    assertThat(version.getVersionLifecycleStatus()).isEqualTo(IntentVersionLifecycleStatus.ACTIVE);
  }

  @Test
  void downstreamFailureAfterInboxReceiptRollsBackTheReceiptSoTheEventStaysRedeliverable() {
    String id = createAcknowledgedIntent();
    String eventId = "evt-downstream-failure-1";
    String payload = eventPayload(id, "v1", "Active", "Active.");
    doThrow(new RuntimeException("simulated webhook enqueue failure"))
        .when(webhookEventServiceSpy)
        .recordIntentStatusChangeEvent(any());

    assertThatThrownBy(() -> projectionService.project("IntentAssuranceEvent", eventId, payload))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("simulated webhook enqueue failure");

    // CR-005: the inbox receipt and the projection side effects are now one transaction, so a
    // downstream failure must roll back the receipt along with everything else -- otherwise Kafka
    // redelivery would see the event as already handled and never retry it, permanently leaving
    // the Intent's lifecycle stale. Admission (createAcknowledgedIntent()) already creates the "v1"
    // IntentVersionRecord in its own, already-committed transaction, so it still exists after this
    // rollback -- what must have rolled back is its in-place transition to ACTIVE.
    assertThat(inboxEventRepository.existsByEventId(eventId)).isFalse();
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(
            versionRepository
                .findByIntentIdAndVersion(id, "v1")
                .orElseThrow()
                .getVersionLifecycleStatus())
        .isEqualTo(IntentVersionLifecycleStatus.ACKNOWLEDGED);
  }

  @Test
  void eventReferencingUnknownVersionCreatesItBeforeTransitioning() {
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent", "evt-v3-active", eventPayload(id, "v3", "Active", "v3 active."));

    IntentVersionRecord version =
        versionRepository.findByIntentIdAndVersion(id, "v3").orElseThrow();
    assertThat(version.getVersionLifecycleStatus()).isEqualTo(IntentVersionLifecycleStatus.ACTIVE);
    assertThat(intentRepository.findById(id).orElseThrow().getProjectedVersion()).isEqualTo("v3");
  }
}
