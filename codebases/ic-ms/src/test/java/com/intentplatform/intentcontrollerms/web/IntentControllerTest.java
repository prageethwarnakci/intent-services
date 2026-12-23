package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupUnavailableException;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationNotFoundException;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRecord;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRouteFamily;
import com.intentplatform.intentcontrollerms.persistence.IntentLifecycleStatus;
import com.intentplatform.intentcontrollerms.persistence.IntentRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.IntentVersionRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.InternalEventOutboxRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.WebhookDeliveryOutboxRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icintentcontroller;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentControllerTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private InternalEventOutboxRecordRepository internalEventOutboxRepository;
  @Autowired private EventSubscriptionRecordRepository subscriptionRepository;
  @Autowired private WebhookDeliveryOutboxRecordRepository webhookOutboxRepository;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  @BeforeEach
  void stubActiveSpecificationByDefault() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", EXPRESSION_IRI));
  }

  private static final String DRAFT_REQUEST =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "humanExpression": "I need a surgical connection in Sydney Hospital.",
        "submit": false,
        "@type": "Intent",
        "@baseType": "Entity"
      }
      """;

  private static final String ADMISSION_REQUEST =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "submit": true,
        "intentSpecification": {
          "id": "ispec-hss-001",
          "specKey": "hospital-surgical-slice-spec"
        },
        "expression": {
          "@type": "JsonLdExpression",
          "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
          "expressionValue": { "context": {} }
        }
      }
      """;

  private static final String ADMISSION_REQUEST_MISSING_SPEC_ID =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "submit": true,
        "expression": {
          "@type": "JsonLdExpression",
          "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
          "expressionValue": { "context": {} }
        }
      }
      """;

  private static final String ADMISSION_REQUEST_MISSING_CONTEXT =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "submit": true,
        "intentSpecification": {
          "id": "ispec-hss-001",
          "specKey": "hospital-surgical-slice-spec"
        },
        "expression": {
          "@type": "JsonLdExpression",
          "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
          "expressionValue": {}
        }
      }
      """;

  private static final String ADMISSION_REQUEST_MALFORMED_CONTEXT =
      """
      {
        "name": "Sydney Hospital Surgical Connection Intent",
        "submit": true,
        "intentSpecification": {
          "id": "ispec-hss-001",
          "specKey": "hospital-surgical-slice-spec"
        },
        "expression": {
          "@type": "JsonLdExpression",
          "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
          "expressionValue": { "context": "not-an-object" }
        }
      }
      """;

  @Test
  void createDraftIntentReturns201WithDraftBodyAndHeaders() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().isCreated())
        .andExpect(header().exists("Location"))
        .andExpect(header().exists("ETag"))
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(jsonPath("$.lifecycleStatus").value("Draft"))
        .andExpect(jsonPath("$.submit").value(false));
  }

  @Test
  void createAndSubmitIntentReturns201WithAcknowledgedBodyAndLinks() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isCreated())
        .andExpect(header().exists("Location"))
        .andExpect(header().exists("ETag"))
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.lifecycleStatus").value("Acknowledged"))
        .andExpect(jsonPath("$.version").value("v1"))
        .andExpect(jsonPath("$._links.self.href").exists())
        .andExpect(jsonPath("$._links.partialUpdate.method").value("PATCH"));
  }

  @Test
  void createIntentWithSubmitTrueMissingIntentSpecificationIdReturns422WithGovernedError()
      throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST_MISSING_SPEC_ID))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("INTENT_SPECIFICATION_ID_REQUIRED"))
        .andExpect(jsonPath("$.status").value(422));
  }

  @Test
  void createIntentWithSubmitTrueMissingExpressionContextReturns422WithGovernedError()
      throws Exception {
    // CR-014: expression.expressionValue.context is request-shape validation (present, is a JSON
    // object), not semantic validation of what the context's values mean -- that's II MS's job.
    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST_MISSING_CONTEXT))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("EXPRESSION_CONTEXT_REQUIRED"))
        .andExpect(jsonPath("$.status").value(422));
  }

  @Test
  void createIntentWithMalformedExpressionContextReturns422WithGovernedError() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST_MALFORMED_CONTEXT))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("EXPRESSION_CONTEXT_REQUIRED"))
        .andExpect(jsonPath("$.status").value(422));
  }

  @Test
  void createIntentWithMismatchedExpressionIriReturns422() throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(
            new ActiveSpecificationLookupResult(
                SPEC_ID, "1.20", "ACTIVE", "https://ime.example.com.au/tio/some-other-slice/v1.0"));

    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("EXPRESSION_IRI_MISMATCH"));
  }

  @Test
  void createIntentWhenIdMsLookupUnavailableReturns503() throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenThrow(
            new IdMsSpecificationLookupUnavailableException(
                "Intent creation or update cannot be accepted because the applicable ACTIVE"
                    + " IntentSpecification could not be confirmed.",
                new RuntimeException("boom")));

    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isServiceUnavailable())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(header().string("Retry-After", "30"))
        .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
        .andExpect(jsonPath("$.reason").value("INTENT_SPECIFICATION_LOOKUP_UNAVAILABLE"));
  }

  /** IC-AC-002: a specification that ID MS reports as not ACTIVE is a 422 at the controller. */
  @Test
  void createIntentWithInactiveSpecificationReturns422SpecificationNotActive() throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(
            new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "RETIRED", EXPRESSION_IRI));

    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("INTENT_SPECIFICATION_NOT_ACTIVE"))
        .andExpect(jsonPath("$.status").value(422));
  }

  /**
   * IC-AC-002 / D8: ID MS returns one 404 for a missing and a non-ACTIVE specification, so the
   * not-found branch states both possibilities.
   */
  @Test
  void createIntentWithUnknownSpecificationReturns422WithDoesNotExistOrNotActiveMessage()
      throws Exception {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenThrow(new IdMsSpecificationNotFoundException("not found"));

    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("INTENT_SPECIFICATION_NOT_ACTIVE"))
        .andExpect(
            jsonPath("$.message")
                .value(
                    "Referenced IntentSpecification "
                        + SPEC_ID
                        + " does not exist or is not ACTIVE."));
  }

  @Test
  void createIntentWithMalformedJsonReturns400() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{not-valid-json"))
        .andExpect(status().isBadRequest())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  @Test
  void retrieveIntentAfterCreateReturns200WithHeadersAndBody() throws Exception {
    String createdId =
        objectMapper
            .readTree(
                mockMvc
                    .perform(
                        post("/intentManagement/v5/intent")
                            .with(user("tester").roles("DEVOPS"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.APPLICATION_JSON)
                            .content(DRAFT_REQUEST))
                    .andReturn()
                    .getResponse()
                    .getContentAsString())
            .path("id")
            .asText();

    mockMvc
        .perform(
            get("/intentManagement/v5/intent/" + createdId).with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(header().exists("ETag"))
        .andExpect(header().string("Content-Location", "/intentManagement/v5/intent/" + createdId))
        .andExpect(jsonPath("$.id").value(createdId))
        .andExpect(jsonPath("$.lifecycleStatus").value("Draft"));
  }

  @Test
  void retrieveIntentReturns404ForUnknownId() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intent/INT-DOES-NOT-EXIST")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isNotFound())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.reason").value("INTENT_NOT_FOUND"));
  }

  @Test
  void listIntentsReturns200WithCountHeadersAndCacheControl() throws Exception {
    mockMvc
        .perform(get("/intentManagement/v5/intent").with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().exists("X-Total-Count"))
        .andExpect(header().exists("X-Result-Count"))
        .andExpect(header().string("Cache-Control", "private, max-age=60"))
        .andExpect(header().exists("ETag"));
  }

  private String createDraftAndReturn(String jsonPathField) throws Exception {
    String responseBody =
        mockMvc
            .perform(
                post("/intentManagement/v5/intent")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(DRAFT_REQUEST))
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(responseBody).path(jsonPathField).asText();
  }

  @Test
  void replaceDraftIntentWithoutSubmitReturns200AndKeepsDraft() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("ETag", not(etag)))
        .andExpect(jsonPath("$.lifecycleStatus").value("Draft"));
  }

  @Test
  void replaceDraftIntentWithSubmitTrueReturns200WithAcknowledgedBody() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isOk())
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.lifecycleStatus").value("Acknowledged"))
        .andExpect(jsonPath("$.version").value("v1"));
  }

  @Test
  void replaceDraftIntentWithSubmitTrueMissingExpressionContextReturns422() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST_MISSING_CONTEXT))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("EXPRESSION_CONTEXT_REQUIRED"));
  }

  @Test
  void replaceIntentWithoutIfMatchReturns428() throws Exception {
    String id = createDraftAndReturn("id");

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().is(428))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"));
  }

  @Test
  void replaceIntentWithMismatchedIfMatchReturns412() throws Exception {
    String id = createDraftAndReturn("id");

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "intent-" + id + "-v99")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"))
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));
  }

  @Test
  void replaceIntentForUnknownIdReturns404() throws Exception {
    mockMvc
        .perform(
            put("/intentManagement/v5/intent/INT-DOES-NOT-EXIST")
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "irrelevant")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
  }

  @Test
  void replaceNonDraftIntentReturns409() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isOk());
    String reAcknowledgedEtag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", reAcknowledgedEtag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().isConflict())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"))
        .andExpect(jsonPath("$.reason").value("INTENT_NOT_DRAFT"));
  }

  @Test
  void terminateIntentReturns202WithTerminatedBody() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag))
        .andExpect(status().isAccepted())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().exists("Location"))
        .andExpect(jsonPath("$.lifecycleStatus").value("Terminated"));
  }

  @Test
  void terminateIntentThenGetReflectsTerminatedStatusNotStaleResourceBody() throws Exception {
    // CR-009: terminateIntent() builds the 202 response and updates the entity's normalized
    // lifecycleStatus/statusReason/statusChangeDate columns, but never rewrites resourceBody --
    // GET used to keep returning the pre-termination status forever. The GET below invalidates and
    // then re-fetches (termination already invalidates the cache), exercising the same overlay
    // path a bypass-cache read would.
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag))
        .andExpect(status().isAccepted());

    mockMvc
        .perform(get("/intentManagement/v5/intent/" + id).with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.lifecycleStatus").value("Terminated"))
        .andExpect(jsonPath("$.statusReason").value("Intent termination requested and accepted."));
  }

  @Test
  void terminateIntentWithoutIfMatchReturns428() throws Exception {
    String id = createDraftAndReturn("id");

    mockMvc
        .perform(delete("/intentManagement/v5/intent/" + id).with(user("tester").roles("DEVOPS")))
        .andExpect(status().is(428))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"));
  }

  @Test
  void terminateIntentWithMismatchedIfMatchReturns412() throws Exception {
    String id = createDraftAndReturn("id");

    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "intent-" + id + "-v99"))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));
  }

  @Test
  void terminateIntentForUnknownIdReturns404() throws Exception {
    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/INT-DOES-NOT-EXIST")
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "irrelevant"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
  }

  private static final MediaType MERGE_PATCH_JSON =
      MediaType.valueOf("application/merge-patch+json");

  @Test
  void patchDraftIntentMergesFieldsAndReturns200() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Patched name\"}"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("ETag", not(etag)))
        .andExpect(jsonPath("$.lifecycleStatus").value("Draft"))
        .andExpect(jsonPath("$.name").value("Patched name"))
        .andExpect(jsonPath("$._links.self.href").value("/intentManagement/v5/intent/" + id));
  }

  @Test
  void patchDraftIntentWithSubmitTrueReturns200WithAcknowledgedBody() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isOk())
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.lifecycleStatus").value("Acknowledged"))
        .andExpect(jsonPath("$.version").value("v1"));
  }

  @Test
  void patchDraftIntentWithSubmitTrueMissingExpressionContextReturns422() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST_MISSING_CONTEXT))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("EXPRESSION_CONTEXT_REQUIRED"));
  }

  @Test
  void patchIntentWithoutIfMatchReturns428() throws Exception {
    String id = createDraftAndReturn("id");

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Patched name\"}"))
        .andExpect(status().is(428))
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"));
  }

  @Test
  void patchIntentWithMismatchedIfMatchReturns412() throws Exception {
    String id = createDraftAndReturn("id");

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "intent-" + id + "-v99")
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Patched name\"}"))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));
  }

  @Test
  void patchIntentForUnknownIdReturns404() throws Exception {
    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/INT-DOES-NOT-EXIST")
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "irrelevant")
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{}"))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
  }

  @Test
  void patchNonDraftIntentReturns409() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isOk());
    String acknowledgedEtag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", acknowledgedEtag)
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Patched name\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"))
        .andExpect(jsonPath("$.reason").value("INTENT_NOT_DRAFT"));
  }

  @Test
  void patchIntentRejectingForbiddenIdFieldReturns400() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"INT-SOME-OTHER-ID\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  // ---- "nothing changes" evidence helpers (IC-AC-004, 023, 024, 025, 026) ----

  /** Everything a rejected request must leave untouched for one Intent. */
  private record StateSnapshot(
      String etag,
      IntentLifecycleStatus status,
      String resourceBody,
      int versionRows,
      long internalOutboxRows,
      long webhookOutboxRows) {}

  private StateSnapshot snapshot(String id) {
    IntentRecord record = intentRepository.findById(id).orElseThrow();
    return new StateSnapshot(
        record.getEtag(),
        record.getLifecycleStatus(),
        record.getResourceBody(),
        versionRepository.findByIntentIdOrderByCreatedAtDesc(id).size(),
        internalEventOutboxRepository.findAll().stream()
            .filter(row -> id.equals(row.getAggregateId()))
            .count(),
        webhookOutboxRepository.count());
  }

  /** Match-all subscriber so a wrongly queued webhook row would be visible in the snapshot. */
  private void ensureMatchAllSubscriber() {
    if (subscriptionRepository.findAll().stream()
        .noneMatch(row -> "sub-controller-nothing-changes".equals(row.getSubscriptionId()))) {
      subscriptionRepository.save(
          new EventSubscriptionRecord(
              "sub-controller-nothing-changes",
              "https://consumer.example.com/listener/intent/events",
              "",
              EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB));
    }
  }

  private String createAcknowledgedAndReturnId() throws Exception {
    String responseBody =
        mockMvc
            .perform(
                post("/intentManagement/v5/intent")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(ADMISSION_REQUEST))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(responseBody).path("id").asText();
  }

  private static final String PATCHED_NAME = "{\"name\":\"Patched name\"}";

  /** IC-AC-004: a malformed request body admits nothing: no Intent row is created. */
  @Test
  void createIntentWithMalformedJsonAdmitsNothing() throws Exception {
    long intents = intentRepository.count();
    long versions = versionRepository.count();
    long outbox = internalEventOutboxRepository.count();

    mockMvc
        .perform(
            post("/intentManagement/v5/intent")
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content("{not-valid-json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

    assertThat(intentRepository.count()).isEqualTo(intents);
    assertThat(versionRepository.count()).isEqualTo(versions);
    assertThat(internalEventOutboxRepository.count()).isEqualTo(outbox);
  }

  /** IC-AC-004 positive control: a valid request on the same path does create the rows. */
  @Test
  void createIntentWithValidAdmissionRequestAdmitsAnIntentAndAVersion() throws Exception {
    long intents = intentRepository.count();
    long versions = versionRepository.count();
    long outbox = internalEventOutboxRepository.count();

    createAcknowledgedAndReturnId();

    assertThat(intentRepository.count()).isEqualTo(intents + 1);
    assertThat(versionRepository.count()).isEqualTo(versions + 1);
    assertThat(internalEventOutboxRepository.count()).isEqualTo(outbox + 1);
  }

  /**
   * IC-AC-023: a PUT whose body id differs from the path id is 400 BAD_REQUEST, nothing changes.
   */
  @Test
  void replaceIntentWithBodyIdDifferentFromPathIdReturns400AndChangesNothing() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    StateSnapshot before = snapshot(id);
    ObjectNode body = (ObjectNode) objectMapper.readTree(DRAFT_REQUEST);
    body.put("id", "INT-SOME-OTHER-ID");

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(body.toString()))
        .andExpect(status().isBadRequest())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

    assertThat(snapshot(id)).isEqualTo(before);
    assertThat(intentRepository.findById("INT-SOME-OTHER-ID")).isEmpty();
  }

  /** IC-AC-023 positive control: a PUT whose body id equals the path id is accepted. */
  @Test
  void replaceIntentWithBodyIdEqualToPathIdSucceeds() throws Exception {
    String id = createDraftAndReturn("id");
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    ObjectNode body = (ObjectNode) objectMapper.readTree(DRAFT_REQUEST);
    body.put("id", id);

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", etag)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(body.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(id))
        .andExpect(jsonPath("$.lifecycleStatus").value("Draft"));
  }

  /** IC-AC-024: PUT without If-Match is 428 and changes nothing. */
  @Test
  void replaceIntentWithoutIfMatchChangesNothing() throws Exception {
    String id = createDraftAndReturn("id");
    StateSnapshot before = snapshot(id);

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().is(428))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));

    assertThat(snapshot(id)).isEqualTo(before);
    assertThat(before.status()).isEqualTo(IntentLifecycleStatus.DRAFT);
  }

  /** IC-AC-024: PATCH without If-Match is 428 and changes nothing. */
  @Test
  void patchIntentWithoutIfMatchChangesNothing() throws Exception {
    String id = createDraftAndReturn("id");
    StateSnapshot before = snapshot(id);

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(PATCHED_NAME))
        .andExpect(status().is(428))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));

    assertThat(snapshot(id)).isEqualTo(before);
  }

  /** IC-AC-024: DELETE without If-Match is 428; the Intent stays Draft and no webhook is queued. */
  @Test
  void terminateIntentWithoutIfMatchChangesNothing() throws Exception {
    ensureMatchAllSubscriber();
    String id = createDraftAndReturn("id");
    StateSnapshot before = snapshot(id);

    mockMvc
        .perform(delete("/intentManagement/v5/intent/" + id).with(user("tester").roles("DEVOPS")))
        .andExpect(status().is(428))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"));

    assertThat(snapshot(id)).isEqualTo(before);
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.DRAFT);
    assertThat(webhookOutboxRepository.findAll())
        .noneMatch(
            row ->
                "IntentDeleteEvent".equals(row.getEventType())
                    && row.getPayloadBody().contains("\"id\":\"" + id + "\""));
  }

  /** IC-AC-025: PUT with a stale If-Match is 412 ETAG_MISMATCH and changes nothing. */
  @Test
  void replaceIntentWithMismatchedIfMatchChangesNothing() throws Exception {
    String id = createDraftAndReturn("id");
    StateSnapshot before = snapshot(id);

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "intent-" + id + "-v99")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(ADMISSION_REQUEST))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"))
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));

    assertThat(snapshot(id)).isEqualTo(before);
  }

  /** IC-AC-025: PATCH with a stale If-Match is 412 ETAG_MISMATCH and changes nothing. */
  @Test
  void patchIntentWithMismatchedIfMatchChangesNothing() throws Exception {
    String id = createDraftAndReturn("id");
    StateSnapshot before = snapshot(id);

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "intent-" + id + "-v99")
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(PATCHED_NAME))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"))
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));

    assertThat(snapshot(id)).isEqualTo(before);
  }

  /** IC-AC-025: DELETE with a stale If-Match is 412; the Intent stays Draft, no webhook queued. */
  @Test
  void terminateIntentWithMismatchedIfMatchChangesNothing() throws Exception {
    ensureMatchAllSubscriber();
    String id = createDraftAndReturn("id");
    StateSnapshot before = snapshot(id);

    mockMvc
        .perform(
            delete("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "intent-" + id + "-v99"))
        .andExpect(status().isPreconditionFailed())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"))
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));

    assertThat(snapshot(id)).isEqualTo(before);
    assertThat(intentRepository.findById(id).orElseThrow().getLifecycleStatus())
        .isEqualTo(IntentLifecycleStatus.DRAFT);
    assertThat(webhookOutboxRepository.findAll())
        .noneMatch(
            row ->
                "IntentDeleteEvent".equals(row.getEventType())
                    && row.getPayloadBody().contains("\"id\":\"" + id + "\""));
  }

  /**
   * IC-AC-026: PUT on a non-Draft Intent is 409 and changes nothing: ETag, status Acknowledged,
   * body, one version row and one IntentValidatedEvent are all unchanged.
   */
  @Test
  void replaceNonDraftIntentChangesNothing() throws Exception {
    String id = createAcknowledgedAndReturnId();
    StateSnapshot before = snapshot(id);
    assertThat(before.status()).isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(before.versionRows()).isEqualTo(1);
    assertThat(before.internalOutboxRows()).isEqualTo(1);

    mockMvc
        .perform(
            put("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", before.etag())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(DRAFT_REQUEST))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("INTENT_NOT_DRAFT"));

    assertThat(snapshot(id)).isEqualTo(before);
  }

  /** IC-AC-026: PATCH on a non-Draft Intent is 409 and changes nothing. */
  @Test
  void patchNonDraftIntentChangesNothing() throws Exception {
    String id = createAcknowledgedAndReturnId();
    StateSnapshot before = snapshot(id);
    assertThat(before.status()).isEqualTo(IntentLifecycleStatus.ACKNOWLEDGED);
    assertThat(before.versionRows()).isEqualTo(1);
    assertThat(before.internalOutboxRows()).isEqualTo(1);

    mockMvc
        .perform(
            patch("/intentManagement/v5/intent/" + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", before.etag())
                .contentType(MERGE_PATCH_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .content(PATCHED_NAME))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("INTENT_NOT_DRAFT"));

    assertThat(snapshot(id)).isEqualTo(before);
  }
}
