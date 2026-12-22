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
 * Added in response to cross-agent code review CR-002 (see {@code
 * .agent-exchange/reviews/active/impl-adr-016-ic-ms-projection-2026-09-20-code-review.md}) on the
 * per-resource-targets GREEN-phase implementation. {@link
 * IntentProjectionServicePerResourceTargetReportingTest} only ever exercises one resource per event
 * (a resource that carries a per-resource {@code targets} echo, or a resource that does not), so
 * its positive and negative cases never prove the projection decision is made independently per
 * resource *within a single event* -- a future event-scoped (rather than resource-scoped)
 * implementation could still pass both of those tests while misattributing targets across
 * resources. This is a separate file rather than an addition to that class: developer changes here
 * must not edit the tester-authored RED-phase test file for this task group.
 *
 * <p>Mirrors {@code IntentProjectionServicePerResourceTargetReportingTest}'s fixture shape.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icprojectionmixedresourcetarget;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentProjectionServiceMixedResourceTargetReportingTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService submissionService;
  @Autowired private IntentProjectionService projectionService;
  @Autowired private IntentReportQueryService reportQueryService;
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
   * A single {@code IntentAssuranceEvent} carrying two {@code current.resources[]} entries in the
   * same array: {@code svc-1} with metrics but deliberately no {@code targets} field, and {@code
   * svc-3} with both metrics and an echoed {@code targets} field (the same worked-example values
   * used elsewhere in this task group).
   */
  private String mixedResourceAssuranceEventPayload(
      String intentId, String version, String lifecycleStatus, String statusReason) {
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

    ObjectNode svc1 = objectMapper.createObjectNode();
    svc1.put("resourceId", "svc-1");
    ArrayNode svc1Roles = objectMapper.createArrayNode();
    svc1Roles.add("primary");
    svc1.set("roles", svc1Roles);
    ObjectNode svc1Metrics = objectMapper.createObjectNode();
    svc1Metrics.put("availabilityPercent", 99.99);
    svc1.set("metrics", svc1Metrics);
    resources.add(svc1);

    ObjectNode svc3 = objectMapper.createObjectNode();
    svc3.put("resourceId", "svc-3");
    ArrayNode svc3Roles = objectMapper.createArrayNode();
    svc3Roles.add("primary");
    svc3.set("roles", svc3Roles);
    ObjectNode svc3Metrics = objectMapper.createObjectNode();
    svc3Metrics.put("availabilityPercent", 99.97);
    svc3Metrics.put("linkSpeedMbps", 100);
    svc3.set("metrics", svc3Metrics);
    ObjectNode svc3Targets = objectMapper.createObjectNode();
    svc3Targets.put("minLinkSpeedMbps", 1000);
    svc3Targets.put("minAvailabilityPercent", 99.5);
    svc3.set("targets", svc3Targets);
    resources.add(svc3);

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
  void perResourceTargetsProjectionIsDecidedIndependentlyPerResourceWithinASingleEvent() {
    // CR-002: proves the per-resource `targets` decision is genuinely per-resource -- not just
    // separately true across two single-resource fixtures, but true when both a non-echoing and
    // an echoing resource are observed within the very same IntentAssuranceEvent.
    String id = createAcknowledgedIntent();

    projectionService.project(
        "IntentAssuranceEvent",
        "evt-" + id + "-mixed-resources-1",
        mixedResourceAssuranceEventPayload(
            id, "v1", "Active", "svc-1 and svc-3 evaluated in the same assurance cycle."));

    JsonNode observationSummary = latestReportExpressionValue(id).path("observationSummary");

    JsonNode svc1 = resourceEntry(observationSummary, "svc-1");
    assertThat(svc1.isMissingNode())
        .as("observationSummary.resources[] must include the svc-1 entry the event echoed")
        .isFalse();
    assertThat(svc1.has("targets"))
        .as(
            "svc-1 carried no `targets` field on the event, so its projected observationSummary"
                + " entry must carry no `targets` list -- even though svc-3, observed in the same"
                + " event, does carry one")
        .isFalse();

    JsonNode svc3 = resourceEntry(observationSummary, "svc-3");
    assertThat(svc3.isMissingNode())
        .as("observationSummary.resources[] must include the svc-3 entry the event echoed")
        .isFalse();
    JsonNode svc3Targets = svc3.path("targets");
    assertThat(svc3Targets.isArray())
        .as(
            "svc-3 carried an echoed `targets` field on the event, so its projected"
                + " observationSummary entry must carry a `targets` list, independent of svc-1's"
                + " absence of one in the same event")
        .isTrue();
    assertThat(svc3Targets).hasSize(2);
  }
}
