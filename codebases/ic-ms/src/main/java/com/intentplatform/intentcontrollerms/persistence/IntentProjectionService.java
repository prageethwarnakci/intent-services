package com.intentplatform.intentcontrollerms.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import java.time.Instant;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Idempotently projects downstream {@code IntentRejectedEvent} and {@code IntentAssuranceEvent}
 * facts onto the external Intent/IntentVersion lifecycle, per ic-ms/ic_ms_design_brief.md sections
 * 10, 17 and 18 and ic-ms/ic_ms_specification.md section 2.8. IC MS does not consume {@code
 * IntentCallbackEvent} or any other internal event type; unrecognised event types on the shared
 * internal topic are ignored. Every {@code IntentAssuranceEvent} also curates an {@code
 * IntentReport} record (see {@link #recordAssuranceReport}), per design brief section 13.
 *
 * <p>{@link #project} records the inbox receipt and applies its projection side effects in one
 * transaction, so either both become durable or neither does: a downstream failure (parsing,
 * lifecycle transition, webhook enqueue) rolls back the receipt too, leaving the event eligible for
 * Kafka redelivery rather than permanently marked handled with no effect ever applied. A genuine
 * concurrent-redelivery race (two deliveries of the same {@code eventId} both passing the pre-check
 * below) surfaces as a thrown {@link DataIntegrityViolationException} from this method; {@link
 * IntentProjectionEventListener} is responsible for treating that specific exception as a safe
 * duplicate-ack rather than a processing failure.
 *
 * <p>The payload-validation and Intent-lookup checks near the top of {@link #project} run
 * <em>before</em> the receipt is recorded, not after, so a malformed payload or a not-yet-existent
 * Intent is never durably marked handled -- but that alone is not sufficient for redelivery: they
 * also throw {@link ServiceException} rather than returning normally. A normal return would make
 * {@link IntentProjectionEventListener#onMessage} complete successfully, which commits the Kafka
 * offset regardless of whether anything was recorded here, silently dropping the event just the
 * same. Throwing is what actually keeps it eligible for redelivery.
 */
@Service
@Transactional
public class IntentProjectionService {

  private static final Logger LOG = LoggerFactory.getLogger(IntentProjectionService.class);

  private static final String INTENT_REJECTED_EVENT = "IntentRejectedEvent";
  private static final String INTENT_ASSURANCE_EVENT = "IntentAssuranceEvent";
  private static final Set<String> SUPPORTED_EVENT_TYPES =
      Set.of(INTENT_REJECTED_EVENT, INTENT_ASSURANCE_EVENT);

  /**
   * CR-015: version-level states a downstream event must never transition out of, per
   * ic-ms/ic_ms_specification.md section 2.8 -- {@code Standby} only re-enters the lifecycle
   * through a fresh {@code Acknowledged} admission (not a direct downstream event), {@code
   * Terminated}/{@code Retired} are governance end-states, and {@code Rejected} never had an {@code
   * activeVersion} to begin with. Superseding a version into {@code Standby}/{@code Terminated}
   * (see {@link #supersedePreviousActiveVersion}) is unaffected by this set: that path transitions
   * *into* these states, not out of them.
   */
  private static final Set<IntentVersionLifecycleStatus>
      VERSION_STATES_CLOSED_TO_DOWNSTREAM_EVENTS =
          Set.of(
              IntentVersionLifecycleStatus.STANDBY,
              IntentVersionLifecycleStatus.TERMINATED,
              IntentVersionLifecycleStatus.RETIRED,
              IntentVersionLifecycleStatus.REJECTED);

  /**
   * ADR-016 / {@code sdd/design-briefs/per-resource-targets-design-brief.md} section 6's
   * target-name convention: a target of the form {@code min<Metric>}/{@code max<Metric>} is
   * evaluated against the observed metric {@code <metric>}, and "the unit is part of both names
   * (…Mbps, …Ms, …Percent) and must match by construction." This extracts that trailing capitalised
   * unit token from a metric name (for example {@code Mbps} from {@code linkSpeedMbps}, {@code
   * Percent} from {@code availabilityPercent}).
   */
  private static final Pattern METRIC_UNIT_SUFFIX_PATTERN = Pattern.compile("([A-Z][a-z0-9]*)$");

  /**
   * Known unit-token renderings for the baseline (ii-ms/ii_ms_specification.md section 6.1: {@code
   * maxLatencyMs}, {@code minAvailabilityPercent}, {@code maxJitterMs}, {@code
   * maxPacketLossPercent}) and ADR-016 Vortex (design brief section 5) target vocabularies. A
   * suffix not in this table falls back to its own lower-cased form rather than failing, since the
   * design brief's convention is that the unit is already embedded in the metric name.
   */
  private static final Map<String, String> KNOWN_UNIT_SUFFIXES =
      Map.of(
          "Ms", "ms",
          "Percent", "percent",
          "Mbps", "Mbps",
          "Minutes", "minutes",
          "Hours", "hours");

  private final IntentRecordRepository intentRepository;
  private final IntentVersionRecordRepository versionRepository;
  private final InboxEventRecordRepository inboxEventRepository;
  private final InboxEventRecorder inboxEventRecorder;
  private final IntentReportRecordRepository reportRepository;
  private final IntentWebhookEventService webhookEventService;
  private final IcMsMetricsService metricsService;
  private final ObjectMapper objectMapper;

  public IntentProjectionService(
      IntentRecordRepository intentRepository,
      IntentVersionRecordRepository versionRepository,
      InboxEventRecordRepository inboxEventRepository,
      InboxEventRecorder inboxEventRecorder,
      IntentReportRecordRepository reportRepository,
      IntentWebhookEventService webhookEventService,
      IcMsMetricsService metricsService,
      ObjectMapper objectMapper) {
    this.intentRepository = intentRepository;
    this.versionRepository = versionRepository;
    this.inboxEventRepository = inboxEventRepository;
    this.inboxEventRecorder = inboxEventRecorder;
    this.reportRepository = reportRepository;
    this.webhookEventService = webhookEventService;
    this.metricsService = metricsService;
    this.objectMapper = objectMapper;
  }

  public void project(String eventType, String eventId, String payloadJson) {
    if (!SUPPORTED_EVENT_TYPES.contains(eventType)) {
      return;
    }
    if (eventId == null || eventId.isBlank()) {
      return;
    }
    if (inboxEventRepository.existsByEventId(eventId)) {
      metricsService.recordIdempotencySkip();
      return;
    }

    // CR-007/CR-008: validate the payload and resolve its Intent *before* recording the inbox
    // receipt, not after, AND signal failure by throwing rather than returning normally. A missing
    // required field or an Intent that doesn't exist yet (which can be a genuine race -- e.g. an
    // assurance event for a just-created Intent whose own transaction hasn't committed yet, or
    // simple out-of-order delivery) must not be recorded as durably handled, which returning
    // normally without recording achieves (CR-007) -- but a normal return also makes
    // IntentProjectionEventListener#onMessage complete successfully, which commits the Kafka
    // offset under `enable-auto-commit: false` regardless of whether anything was recorded (CR-008:
    // "not recorded" and "not committed" are independent, and only the latter actually controls
    // redelivery). Throwing is what prevents the offset commit and lets the broker redeliver.
    JsonNode body = readBody(payloadJson);
    String intentId = body.path("intentId").asText(null);
    String intentVersion = body.path("intentVersion").asText(null);
    String lifecycleStatusExternal = body.path("lifecycleStatus").asText(null);
    String statusReason = body.path("statusReason").asText(null);

    if (intentId == null || intentVersion == null || lifecycleStatusExternal == null) {
      LOG.warn(
          "Rejecting {} (eventId={}) missing intentId/intentVersion/lifecycleStatus",
          eventType,
          eventId);
      throw new ServiceException(
          "Projection event " + eventId + " is missing intentId/intentVersion/lifecycleStatus");
    }

    Optional<IntentRecord> intentOpt = intentRepository.findById(intentId);
    if (intentOpt.isEmpty()) {
      LOG.warn("Rejecting {} (eventId={}) for unknown Intent {}", eventType, eventId, intentId);
      throw new ServiceException(
          "Projection event " + eventId + " references unknown Intent " + intentId);
    }

    // Record the inbox receipt before running any other side effect, not after, and in this same
    // transaction (see InboxEventRecorder's javadoc): a concurrent redelivery of the same eventId
    // that raced past the existsByEventId check above fails fast here on the event_id primary
    // key, and a failure anywhere below rolls back this receipt along with it rather than leaving
    // the event permanently -- and wrongly -- marked handled. This method deliberately does not
    // catch the DataIntegrityViolationException a genuine race throws;
    // IntentProjectionEventListener does, once this transaction has already rolled back.
    inboxEventRecorder.recordIfNew(eventId, eventType, payloadJson);

    IntentRecord intent = intentOpt.get();
    Instant now = Instant.now();
    IntentVersionLifecycleStatus versionStatus =
        IntentVersionLifecycleStatus.fromExternalValue(lifecycleStatusExternal);
    IntentLifecycleStatus intentStatus =
        IntentLifecycleStatus.fromExternalValue(lifecycleStatusExternal);

    // CR-015: a stale or out-of-order downstream event (redelivered late, or simply overtaken by
    // a more recent termination/supersede) must not resurrect an Intent or version that has
    // already left the live lifecycle -- unlike CR-007/008's cases, redelivery can never make a
    // stale event valid, so this checks and skips here rather than throwing to force a retry that
    // would never help. The receipt was already recorded above, so this event is durably handled
    // either way. Termination is checked at the Intent level (it isn't reflected on every
    // non-active version), and the closed-state set below is checked at the version level; see
    // IntentVersionLifecycleStatus's own transitions in ic-ms/ic_ms_specification.md section 2.8
    // for why these four are terminal from a downstream event's perspective: Standby only re-enters
    // through a fresh Acknowledged admission, Terminated/Retired are governance end-states, and
    // Rejected never had an activeVersion to begin with.
    if (intent.getLifecycleStatus() == IntentLifecycleStatus.TERMINATED) {
      LOG.warn(
          "Ignoring {} (eventId={}) for Intent {}: Intent is already Terminated and does not"
              + " accept further lifecycle transitions from downstream events",
          eventType,
          eventId,
          intentId);
      return;
    }

    IntentVersionRecord version =
        versionRepository
            .findByIntentIdAndVersion(intentId, intentVersion)
            .orElseGet(
                () ->
                    versionRepository.save(
                        new IntentVersionRecord(
                            intentId,
                            intentVersion,
                            IntentVersionLifecycleStatus.ACKNOWLEDGED,
                            intent.getIntentSpecificationId(),
                            payloadJson)));
    if (VERSION_STATES_CLOSED_TO_DOWNSTREAM_EVENTS.contains(version.getVersionLifecycleStatus())
        && version.getVersionLifecycleStatus() != versionStatus) {
      LOG.warn(
          "Ignoring {} (eventId={}) for Intent {} version {}: version is already {} and does not"
              + " accept further transitions from downstream events",
          eventType,
          eventId,
          intentId,
          intentVersion,
          version.getVersionLifecycleStatus());
      return;
    }
    version.transitionTo(versionStatus, now);
    versionRepository.save(version);

    if (versionStatus == IntentVersionLifecycleStatus.ACTIVE) {
      supersedePreviousActiveVersion(intent, intentVersion, now);
      intent.setProjectedVersion(intentVersion);
      applyProjectedVersionToResourceBody(intent, intentVersion);
    }

    intent.projectLifecycle(intentStatus, statusReason, now);
    intent.generateNextEtag();
    intentRepository.save(intent);
    webhookEventService.recordIntentStatusChangeEvent(intent);

    if (INTENT_ASSURANCE_EVENT.equals(eventType)) {
      recordAssuranceReport(
          intentId, intentVersion, lifecycleStatusExternal, statusReason, now, body);
    }
  }

  /**
   * CR-010: curates an {@code IntentReport} from the assurance facts this method parses out of the
   * event, per ic-ms/ic_ms_design_brief.md section 13's default report areas. Beyond the always-
   * present {@code version}/{@code lifecycleStatus}/{@code statusReason} plus a generated {@code
   * reportTime}/{@code summary}, this also projects {@code targetSummary} (Intent-level {@code
   * expression.context.targets} matched against observed metrics under {@code current.resources[]})
   * and {@code observationSummary} (the {@code current.resources[]} observation itself, including
   * ADR-016's optional per-resource {@code targets} echo -- see {@link #buildTargetSummary} and
   * {@link #buildObservationSummary}) -- both governed by ic-ms/ic_ms_specification.md section
   * 11.3's worked example and {@code
   * openspec/changes/adr-016-per-resource-targets/specs/ic-ms-per-resource-target-reporting/spec.md}.
   * {@code serviceSummary}/{@code resourceSummary} remain unbuilt: this service has no source for
   * them yet and inventing a schema for data it cannot confirm would risk fabricating report
   * content. One report is created per successfully processed assurance event (not per redelivery:
   * this runs after the inbox receipt is durably recorded in the same transaction, so a genuine
   * duplicate never reaches here), giving the audit/history trail {@code
   * IntentReportRecordRepository#findByIntentIdOrderByCreatedAtDesc} already expects. Only {@code
   * IntentAssuranceEvent} produces a report, not {@code IntentRejectedEvent}: the design brief
   * frames {@code IntentReport} as being "based on assurance truth from IA MS" specifically, and a
   * semantic-rejection outcome from II MS is a different kind of fact.
   */
  private void recordAssuranceReport(
      String intentId,
      String intentVersion,
      String lifecycleStatusExternal,
      String statusReason,
      Instant reportTime,
      JsonNode eventBody) {
    ObjectNode reportBody = objectMapper.createObjectNode();
    reportBody.put("version", intentVersion);
    reportBody.put("lifecycleStatus", lifecycleStatusExternal);
    reportBody.put("reportTime", reportTime.toString());
    reportBody.put(
        "summary",
        "Assurance outcome for Intent version "
            + intentVersion
            + ": "
            + lifecycleStatusExternal
            + ".");
    if (statusReason != null && !statusReason.isBlank()) {
      reportBody.put("statusReason", statusReason);
    }

    JsonNode intentLevelTargets = eventBody.path("expression").path("context").path("targets");
    JsonNode resources = eventBody.path("current").path("resources");
    ObjectNode targetSummary = buildTargetSummary(intentLevelTargets, resources);
    if (targetSummary != null) {
      reportBody.set("targetSummary", targetSummary);
    }
    ObjectNode observationSummary = buildObservationSummary(resources, reportTime);
    if (observationSummary != null) {
      reportBody.set("observationSummary", observationSummary);
    }

    String reportId = "rep-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    IntentReportRecord report =
        reportRepository.save(new IntentReportRecord(reportId, intentId, writeJson(reportBody)));
    // CR-016: notify subscribers filtering on IntentReportCreateEvent, not just persist the
    // report for polling.
    webhookEventService.recordIntentReportCreateEvent(report);
  }

  /**
   * Projects the Intent-level {@code targetSummary} (ic-ms/ic_ms_specification.md section 11.3):
   * each {@code expression.context.targets} entry, matched by name against the first {@code
   * current.resources[]} entry that observed the corresponding metric (per the {@code
   * min<Metric>}/{@code max<Metric>} naming convention -- see {@link #observedMetricNameFor}).
   * Returns {@code null} (nothing to project) rather than an empty object when there are no
   * Intent-level targets, or none of them have a matching observed metric -- this method never
   * fabricates a fact IC MS did not actually observe. Unaffected by any per-resource {@code
   * targets} echo (ADR-016): this only reads {@code current.resources[].metrics}, never {@code
   * current.resources[].targets}, so its output is identical whether or not a resource on the event
   * carries a per-resource targets echo.
   */
  private ObjectNode buildTargetSummary(JsonNode intentLevelTargets, JsonNode resources) {
    if (!intentLevelTargets.isObject() || intentLevelTargets.isEmpty()) {
      return null;
    }
    ArrayNode targets = objectMapper.createArrayNode();
    Iterator<Map.Entry<String, JsonNode>> fields = intentLevelTargets.fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> field = fields.next();
      String targetName = field.getKey();
      String metricName = observedMetricNameFor(targetName);
      if (metricName == null) {
        continue;
      }
      JsonNode observedValue = findObservedMetricValue(resources, metricName);
      if (observedValue == null) {
        continue;
      }
      ObjectNode targetEntry = objectMapper.createObjectNode();
      targetEntry.put("name", targetName);
      targetEntry.set("target", field.getValue());
      targetEntry.set("observedValue", observedValue);
      targetEntry.put("unit", unitForMetricName(metricName));
      targets.add(targetEntry);
    }
    if (targets.isEmpty()) {
      return null;
    }
    ObjectNode targetSummary = objectMapper.createObjectNode();
    targetSummary.set("targets", targets);
    return targetSummary;
  }

  /**
   * Projects {@code observationSummary} (ic-ms/ic_ms_specification.md section 11.3) from {@code
   * current.resources[]}: one entry per observed resource carrying {@code resourceId}, {@code role}
   * (the first entry of that resource's {@code roles[]}, when present) and {@code metrics} exactly
   * as echoed. When a resource entry also carries the optional {@code targets} field (ADR-016
   * Decision 8), that resource's projected entry also carries a {@code targets} list -- see {@link
   * #buildPerResourceTargets}. Returns {@code null} when {@code current.resources[]} is absent or
   * empty, matching this service's no-fabrication rule.
   */
  private ObjectNode buildObservationSummary(JsonNode resources, Instant observedAt) {
    if (!resources.isArray() || resources.isEmpty()) {
      return null;
    }
    ArrayNode resourceEntries = objectMapper.createArrayNode();
    for (JsonNode resource : resources) {
      ObjectNode entry = objectMapper.createObjectNode();
      String resourceId = resource.path("resourceId").asText(null);
      if (resourceId != null) {
        entry.put("resourceId", resourceId);
      }
      JsonNode roles = resource.path("roles");
      if (roles.isArray() && !roles.isEmpty()) {
        entry.put("role", roles.get(0).asText());
      }
      JsonNode metrics = resource.path("metrics");
      if (metrics.isObject()) {
        entry.set("metrics", metrics);
      }
      ArrayNode perResourceTargets = buildPerResourceTargets(resource);
      if (perResourceTargets != null) {
        entry.set("targets", perResourceTargets);
      }
      resourceEntries.add(entry);
    }
    ObjectNode observationSummary = objectMapper.createObjectNode();
    observationSummary.put("observedAt", observedAt.toString());
    observationSummary.set("resources", resourceEntries);
    return observationSummary;
  }

  /**
   * ADR-016 Decision 8 / {@code
   * openspec/changes/adr-016-per-resource-targets/specs/ic-ms-per-resource-target-reporting/spec.md}:
   * projects a {@code current.resources[]} entry's optional {@code targets} field (its full
   * effective target set) into a fact-only {@code name}/{@code target}/{@code observedValue}/
   * {@code unit} list, matched against that same resource's own {@code metrics} -- never against
   * another resource's metrics, and never adding a compliance label, verdict or derived status
   * field. Returns {@code null} when the resource carries no {@code targets} field (or none of its
   * echoed target names resolve against its own observed metrics), so the resource's projected
   * {@code observationSummary} entry then carries no {@code targets} list either.
   */
  private ArrayNode buildPerResourceTargets(JsonNode resource) {
    JsonNode targets = resource.path("targets");
    if (!targets.isObject() || targets.isEmpty()) {
      return null;
    }
    JsonNode metrics = resource.path("metrics");
    ArrayNode entries = objectMapper.createArrayNode();
    Iterator<Map.Entry<String, JsonNode>> fields = targets.fields();
    while (fields.hasNext()) {
      Map.Entry<String, JsonNode> field = fields.next();
      String targetName = field.getKey();
      String metricName = observedMetricNameFor(targetName);
      if (metricName == null || !metrics.has(metricName)) {
        continue;
      }
      ObjectNode entry = objectMapper.createObjectNode();
      entry.put("name", targetName);
      entry.set("target", field.getValue());
      entry.set("observedValue", metrics.get(metricName));
      entry.put("unit", unitForMetricName(metricName));
      entries.add(entry);
    }
    return entries.isEmpty() ? null : entries;
  }

  /**
   * Open item (code review {@code impl-adr-016-ic-ms-projection-2026-09-20-code-review.md}, CR-001;
   * tracked in {@code openspec/changes/adr-016-per-resource-targets/design.md}'s Open Questions):
   * no governing artefact -- {@code ic-ms/ic_ms_specification.md} section 11.3, its design/solution
   * briefs, or ADR-016's spec delta -- defines an aggregation rule for {@code targetSummary} when
   * more than one {@code current.resources[]} entry on the same event could report the observed
   * value for the same target's metric. This picks the first matching array entry as a provisional
   * default; it is untested beyond fixtures with one relevant resource per metric, and event-array
   * ordering is not documented as semantically meaningful anywhere in the governing specs.
   */
  private JsonNode findObservedMetricValue(JsonNode resources, String metricName) {
    if (!resources.isArray()) {
      return null;
    }
    for (JsonNode resource : resources) {
      JsonNode metrics = resource.path("metrics");
      if (metrics.has(metricName)) {
        return metrics.get(metricName);
      }
    }
    return null;
  }

  /**
   * design-briefs/per-resource-targets-design-brief.md section 6's target-name convention: {@code
   * min<Metric>}/{@code max<Metric>} is evaluated against the observed metric {@code <metric>}
   * (first character lower-cased). Returns {@code null} for a target name that does not conform (IC
   * MS does not evaluate compliance, so a non-conforming name is simply not matched to an observed
   * metric here -- see the design brief for IA MS's stricter fail-closed rule on the evaluation
   * side).
   */
  private String observedMetricNameFor(String targetName) {
    if (targetName == null || targetName.length() <= 3) {
      return null;
    }
    if (!targetName.startsWith("min") && !targetName.startsWith("max")) {
      return null;
    }
    String metric = targetName.substring(3);
    return Character.toLowerCase(metric.charAt(0)) + metric.substring(1);
  }

  private String unitForMetricName(String metricName) {
    Matcher matcher = METRIC_UNIT_SUFFIX_PATTERN.matcher(metricName);
    if (!matcher.find()) {
      return "";
    }
    String suffix = matcher.group(1);
    return KNOWN_UNIT_SUFFIXES.getOrDefault(suffix, suffix.toLowerCase(Locale.ROOT));
  }

  private void supersedePreviousActiveVersion(
      IntentRecord intent, String newActiveVersion, Instant now) {
    String previousVersion = intent.getProjectedVersion();
    if (previousVersion == null || previousVersion.equals(newActiveVersion)) {
      return;
    }
    versionRepository
        .findByIntentIdAndVersion(intent.getId(), previousVersion)
        .ifPresent(
            previous -> {
              IntentVersionLifecycleStatus previousStatus = previous.getVersionLifecycleStatus();
              if (previousStatus == IntentVersionLifecycleStatus.ACTIVE
                  || previousStatus == IntentVersionLifecycleStatus.DEGRADED
                  || previousStatus == IntentVersionLifecycleStatus.PAUSED) {
                previous.transitionTo(IntentVersionLifecycleStatus.STANDBY, now);
                versionRepository.save(previous);
              } else if (previousStatus == IntentVersionLifecycleStatus.REJECTED
                  || previousStatus == IntentVersionLifecycleStatus.FAILED) {
                previous.transitionTo(IntentVersionLifecycleStatus.TERMINATED, now);
                versionRepository.save(previous);
              }
            });
  }

  private void applyProjectedVersionToResourceBody(IntentRecord intent, String projectedVersion) {
    JsonNode existing = readResourceBody(intent.getResourceBody());
    if (!(existing instanceof ObjectNode resourceBody)) {
      return;
    }
    resourceBody.put("version", projectedVersion);
    intent.setResourceBody(writeJson(resourceBody));
  }

  private JsonNode readResourceBody(String resourceBody) {
    try {
      return objectMapper.readTree(resourceBody);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to parse stored Intent resource");
    }
  }

  private String writeJson(ObjectNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to serialize Intent resource");
    }
  }

  private JsonNode readBody(String payloadJson) {
    try {
      return objectMapper.readTree(payloadJson).path("body");
    } catch (JsonProcessingException exception) {
      throw new ServiceException("Unable to parse downstream event payload");
    }
  }
}
