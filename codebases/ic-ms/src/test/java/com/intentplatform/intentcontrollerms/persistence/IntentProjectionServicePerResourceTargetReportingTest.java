package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * RED-phase coverage for ADR-016 / openspec change {@code adr-016-per-resource-targets} task group
 * 3 (IC MS report projection), tasks 3.2-3.3: {@code
 * specs/ic-ms-per-resource-target-reporting/spec.md}.
 *
 * <p>Mirrors {@link IntentProjectionServiceTest}'s {@code @SpringBootTest}/H2 style and fixture
 * shape, extended with the {@code expression.context.targets} and {@code current.resources[]}
 * fields that {@code e2e/intent_internal_events_specification.md} §11.4/§11.8 already document for
 * {@code IntentAssuranceEvent} (baseline, pre-ADR-016) plus the optional per-resource {@code
 * targets} echo ADR-016 Decision 8 adds to a {@code current.resources[]} entry.
 *
 * <p>As of this test's authoring, {@link IntentProjectionService#recordAssuranceReport} does not
 * parse {@code expression}/{@code current} from the event body at all -- see that method's own
 * javadoc ("richer areas ... require raw fields IA MS's IntentAssuranceEvent payload isn't
 * confirmed to carry and this service doesn't otherwise parse"). That gap predates ADR-016 (the
 * baseline {@code current.resources[].metrics} shape is already governed by {@code
 * e2e/intent_internal_events_specification.md} §11.8, independent of this change), so every test
 * below is expected to fail for that reason -- production code has no {@code
 * observationSummary}/{@code targetSummary} projection to exercise yet, not just no per-resource
 * {@code targets} echo. The developer (GREEN phase) must build the baseline {@code
 * observationSummary.resources[]}/{@code targetSummary} projection from {@code
 * expression.context.targets} and {@code current.resources[].metrics} before layering the ADR-016
 * {@code targets} echo on top; this is not scope invented by this test file, it follows directly
 * from ic-ms/ic_ms_specification.md §11.3's already-delta'd example output shape.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icprojectionperresourcetarget;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentProjectionServicePerResourceTargetReportingTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService submissionService;
  @Autowired private IntentProjectionService projectionService;
  @Autowired private IntentReportQueryService reportQueryService;
  @Autowired private IntentReportRecordRepository reportRepository;
  @Autowired private ObjectMapper objectMapper;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  private ObjectNode admissionRequest() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Vortex Box-to-Box Migration Intent");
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

  /**
   * Extends the existing {@code IntentProjectionServiceTest#eventPayload} fixture shape with the
   * {@code expression.context.targets} and {@code current.resources[]} fields that {@code
   * e2e/intent_internal_events_specification.md} §11.4/§11.8 already document for {@code
   * IntentAssuranceEvent}, so a resource entry can optionally carry the ADR-016 per-resource {@code
   * targets} echo (Decision 8).
   *
   * @param resourceIds the resource entries to add to {@code current.resources[]}. The fixed
   *     metric/target values below reproduce ic-ms/ic_ms_specification.md §11.3's worked "svc-3"
   *     fragment (design brief §5.4) whenever {@code "svc-3"} is one of the supplied ids -- the
   *     only id in this fixture that carries a per-resource {@code targets} echo. Any other id
   *     (e.g. {@code "svc-1"}) is added as a purely Intent-level resource with no {@code targets}
   *     field.
   */
  private String assuranceEventPayloadWithResources(
      String intentId,
      String version,
      String lifecycleStatus,
      String statusReason,
      String... resourceIds) {
    ObjectNode body = objectMapper.createObjectNode();
    body.put("intentId", intentId);
    body.put("intentVersion", version);
    body.put("lifecycleStatus", lifecycleStatus);
    body.put("statusReason", statusReason);

    ObjectNode expression = objectMapper.createObjectNode();
    ObjectNode context = objectMapper.createObjectNode();
    ObjectNode intentLevelTargets = objectMapper.createObjectNode();
    intentLevelTargets.put("minAvailabilityPercent", 99.5);
    context.set("targets", intentLevelTargets);
    expression.set("context", context);
    body.set("expression", expression);

    ArrayNode resources = objectMapper.createArrayNode();
    for (String resourceId : resourceIds) {
      ObjectNode resource = objectMapper.createObjectNode();
      resource.put("resourceId", resourceId);
      ArrayNode roles = objectMapper.createArrayNode();
      roles.add("primary");
      resource.set("roles", roles);
      ObjectNode metrics = objectMapper.createObjectNode();
      metrics.put("availabilityPercent", 99.97);
      if ("svc-3".equals(resourceId)) {
        metrics.put("linkSpeedMbps", 100);
        ObjectNode targets = objectMapper.createObjectNode();
        targets.put("minLinkSpeedMbps", 1000);
        targets.put("minAvailabilityPercent", 99.5);
        resource.set("targets", targets);
      }
      resource.set("metrics", metrics);
      resources.add(resource);
    }
    ObjectNode current = objectMapper.createObjectNode();
    current.set("resources", resources);
    body.set("current", current);

    ObjectNode envelope = objectMapper.createObjectNode();
    envelope.set("body", body);
    return envelope.toString();
  }

  private JsonNode latestReportExpressionValue(String intentId) {
    IntentReportQueryService.IntentReportListResult listed =
        reportQueryService.listReports(intentId, null, true);
    assertThat(listed.items()).isNotEmpty();
    return listed.items().get(0).path("expression").path("expressionValue");
  }

  private JsonNode resourceEntry(JsonNode observationSummary, String resourceId) {
    for (JsonNode candidate : observationSummary.path("resources")) {
      if (resourceId.equals(candidate.path("resourceId").asText(null))) {
        return candidate;
      }
    }
    return objectMapper.missingNode();
  }

  @Test
  void
      assuranceEventEchoingPerResourceTargetsProjectsThemOntoTheMatchingObservationSummaryResourceEntry() {
    // ADR-016 task 3.2, positive scenario: IntentAssuranceEvent.current.resources[] carries a
    // `targets` field for "svc-3" -- IntentReport.observationSummary.resources[] for that same
    // resource must carry a `targets` list with one entry per echoed target (name, target,
    // observedValue, unit), sourced from the echoed effective target and the observed metric.
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-per-resource-targets-1",
        assuranceEventPayloadWithResources(
            id, "v1", "Active", "svc-3 evaluated against its own effective targets.", "svc-3"));

    JsonNode expressionValue = latestReportExpressionValue(id);
    JsonNode observationSummary = expressionValue.path("observationSummary");
    JsonNode svc3 = resourceEntry(observationSummary, "svc-3");
    assertThat(svc3.isMissingNode())
        .as("observationSummary.resources[] must include the svc-3 entry the event echoed")
        .isFalse();

    JsonNode targets = svc3.path("targets");
    assertThat(targets.isArray())
        .as(
            "svc-3 carried an echoed `targets` field on the event, so its projected"
                + " observationSummary entry must carry a `targets` list")
        .isTrue();
    assertThat(targets).hasSize(2);

    JsonNode minLinkSpeed = findByName(targets, "minLinkSpeedMbps");
    assertThat(minLinkSpeed.path("target").asInt()).isEqualTo(1000);
    assertThat(minLinkSpeed.path("observedValue").asInt()).isEqualTo(100);
    assertThat(minLinkSpeed.path("unit").asText()).isEqualTo("Mbps");

    JsonNode minAvailability = findByName(targets, "minAvailabilityPercent");
    assertThat(minAvailability.path("target").asDouble()).isEqualTo(99.5);
    assertThat(minAvailability.path("observedValue").asDouble()).isEqualTo(99.97);
    assertThat(minAvailability.path("unit").asText()).isEqualTo("percent");
  }

  @Test
  void assuranceEventResourceWithNoEchoedTargetsProjectsNoTargetsListForThatResource() {
    // ADR-016 task 3.2, negative scenario (also the safety net for dark-deployment task 3.5):
    // a resource entry on the event with no `targets` field (purely Intent-level) must produce
    // no `targets` list on the corresponding observationSummary entry.
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-no-echoed-targets-1",
        assuranceEventPayloadWithResources(
            id, "v1", "Active", "svc-1 evaluated purely against Intent-level targets.", "svc-1"));

    JsonNode expressionValue = latestReportExpressionValue(id);
    JsonNode observationSummary = expressionValue.path("observationSummary");
    JsonNode svc1 = resourceEntry(observationSummary, "svc-1");
    assertThat(svc1.isMissingNode())
        .as("observationSummary.resources[] must include the svc-1 entry the event echoed")
        .isFalse();

    assertThat(svc1.has("targets"))
        .as(
            "svc-1 carried no `targets` field on the event, so its projected observationSummary"
                + " entry must carry no `targets` list either")
        .isFalse();
  }

  @Test
  void
      projectedPerResourceTargetsCarryOnlyNameTargetObservedValueAndUnitNoComplianceOrVerdictField() {
    // ADR-016 task 3.3: the projected `targets` list must be fact-only -- no compliance label,
    // pass/fail verdict, or derived status field alongside name/target/observedValue/unit. Assert
    // field-presence explicitly (exact key set), not just that the test otherwise passes.
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-fact-only-1",
        assuranceEventPayloadWithResources(
            id, "v1", "Active", "svc-3 evaluated against its own effective targets.", "svc-3"));

    JsonNode expressionValue = latestReportExpressionValue(id);
    JsonNode svc3 = resourceEntry(expressionValue.path("observationSummary"), "svc-3");
    JsonNode targets = svc3.path("targets");
    assertThat(targets.isArray()).isTrue();

    for (JsonNode targetEntry : targets) {
      java.util.Set<String> fieldNames = new java.util.HashSet<>();
      targetEntry.fieldNames().forEachRemaining(fieldNames::add);
      assertThat(fieldNames)
          .as(
              "a projected per-resource target entry must carry exactly name/target/"
                  + "observedValue/unit -- no compliance label, verdict, or derived status field")
          .containsExactlyInAnyOrder("name", "target", "observedValue", "unit");
      assertThat(targetEntry.has("status")).isFalse();
      assertThat(targetEntry.has("compliant")).isFalse();
      assertThat(targetEntry.has("verdict")).isFalse();
      assertThat(targetEntry.has("passed")).isFalse();
    }
  }

  @Test
  void targetSummaryIsUnchangedByPresenceOrAbsenceOfPerResourceTargetsOnAResource() {
    // ADR-016 task 3.2's "leaving targetSummary unchanged" clause: targetSummary must be
    // identical whether or not a given resource on the event carries a per-resource `targets`
    // echo, given the same Intent-level expression.context.targets.
    String withPerResourceTargets = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + withPerResourceTargets + "-target-summary-with",
        assuranceEventPayloadWithResources(
            withPerResourceTargets, "v1", "Active", "with per-resource targets", "svc-3"));
    JsonNode targetSummaryWith =
        latestReportExpressionValue(withPerResourceTargets).path("targetSummary");

    String withoutPerResourceTargets = createAcknowledgedIntent();
    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + withoutPerResourceTargets + "-target-summary-without",
        assuranceEventPayloadWithResources(
            withoutPerResourceTargets, "v1", "Active", "without per-resource targets", "svc-1"));
    JsonNode targetSummaryWithout =
        latestReportExpressionValue(withoutPerResourceTargets).path("targetSummary");

    assertThat(targetSummaryWith)
        .as(
            "targetSummary must keep its existing shape/meaning regardless of whether any"
                + " resource on the event carries a per-resource targets echo")
        .isEqualTo(targetSummaryWithout);
  }

  private JsonNode findByName(JsonNode targets, String name) {
    for (JsonNode candidate : targets) {
      if (name.equals(candidate.path("name").asText(null))) {
        return candidate;
      }
    }
    return objectMapper.missingNode();
  }
}
