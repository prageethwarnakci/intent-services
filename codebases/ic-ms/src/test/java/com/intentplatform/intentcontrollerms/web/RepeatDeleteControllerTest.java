package com.intentplatform.intentcontrollerms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRecord;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRouteFamily;
import com.intentplatform.intentcontrollerms.persistence.IntentRecord;
import com.intentplatform.intentcontrollerms.persistence.IntentRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.IntentVersionRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.InternalEventOutboxRecord;
import com.intentplatform.intentcontrollerms.persistence.InternalEventOutboxRecordRepository;
import com.intentplatform.intentcontrollerms.persistence.WebhookDeliveryOutboxRecordRepository;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * RED tests (decision C), HTTP contract: a repeat DELETE with a matching If-Match on a Terminated
 * Intent is 409 INVALID_STATE_TRANSITION / INTENT_ALREADY_TERMINATED, X-Platform-Extension false,
 * and changes nothing; If-Match is checked first (428 / 412 keep precedence).
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icrepeatdelete;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RepeatDeleteControllerTest {

  private static final String ROUTE = "/intentManagement/v5/intent/";
  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  private static final String DRAFT_REQUEST =
      """
      {
        "name": "Repeat delete Draft Intent",
        "humanExpression": "I need a surgical connection in Sydney Hospital.",
        "submit": false,
        "@type": "Intent",
        "@baseType": "Entity"
      }
      """;

  private static final String ADMISSION_REQUEST =
      """
      {
        "name": "Repeat delete Acknowledged Intent",
        "submit": true,
        "intentSpecification": { "id": "ispec-hss-001", "specKey": "hospital-surgical-slice-spec" },
        "expression": {
          "@type": "JsonLdExpression",
          "iri": "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0",
          "expressionValue": { "context": {} }
        }
      }
      """;

  @Autowired private MockMvc mockMvc;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private InternalEventOutboxRecordRepository internalOutboxRepository;
  @Autowired private WebhookDeliveryOutboxRecordRepository webhookOutboxRepository;
  @Autowired private EventSubscriptionRecordRepository subscriptionRepository;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;

  @BeforeEach
  void stubActiveSpecification() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", EXPRESSION_IRI));
  }

  private String create(String body) throws Exception {
    String response =
        mockMvc
            .perform(
                post("/intentManagement/v5/intent")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return objectMapper.readTree(response).path("id").asText();
  }

  /** Terminates the Intent once and returns the ETag from the 202 response. */
  private String terminateOnce(String id) throws Exception {
    String etag = intentRepository.findById(id).orElseThrow().getEtag();
    return mockMvc
        .perform(delete(ROUTE + id).with(user("tester").roles("DEVOPS")).header("If-Match", etag))
        .andExpect(status().isAccepted())
        .andReturn()
        .getResponse()
        .getHeader("ETag");
  }

  private long deleteEventRows(String subscriptionId) {
    return webhookOutboxRepository.findAll().stream()
        .filter(row -> subscriptionId.equals(row.getSubscriptionId()))
        .filter(row -> "IntentDeleteEvent".equals(row.getEventType()))
        .count();
  }

  private Set<String> internalOutboxIds(String intentId) {
    return internalOutboxRepository.findAll().stream()
        .filter(row -> intentId.equals(row.getAggregateId()))
        .map(InternalEventOutboxRecord::getRecordId)
        .collect(Collectors.toSet());
  }

  private List<String> versionSnapshot(String intentId) {
    return versionRepository.findByIntentIdOrderByCreatedAtDesc(intentId).stream()
        .map(
            v ->
                v.getRecordId()
                    + "|"
                    + v.getVersion()
                    + "|"
                    + v.getVersionLifecycleStatus()
                    + "|"
                    + v.getTerminatedAt())
        .toList();
  }

  @Test
  void repeatDeleteWithMatchingIfMatchReturns409AlreadyTerminatedAndChangesNothing()
      throws Exception {
    String id = create(ADMISSION_REQUEST);
    String subscription = "sub-repeat-http-" + id;
    subscriptionRepository.save(
        new EventSubscriptionRecord(
            subscription,
            "https://consumer.example.com/listener/" + subscription,
            "eventType=IntentDeleteEvent",
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB));
    String terminatedEtag = terminateOnce(id);

    IntentRecord before = intentRepository.findById(id).orElseThrow();
    String storedEtagBefore = before.getEtag();
    String bodyBefore = before.getResourceBody();
    var terminatedAtBefore = before.getTerminatedAt();
    List<String> versionsBefore = versionSnapshot(id);
    Set<String> outboxBefore = internalOutboxIds(id);
    String getBefore =
        mockMvc
            .perform(get(ROUTE + id).with(user("tester").roles("DEVOPS")))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(deleteEventRows(subscription)).isEqualTo(1);

    mockMvc
        .perform(
            delete(ROUTE + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", terminatedEtag))
        .andExpect(status().isConflict())
        .andExpect(header().string("X-Platform-Extension", "false"))
        .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"))
        .andExpect(jsonPath("$.reason").value("INTENT_ALREADY_TERMINATED"))
        .andExpect(jsonPath("$.status").value(409));

    IntentRecord after = intentRepository.findById(id).orElseThrow();
    assertThat(after.getEtag()).isEqualTo(storedEtagBefore);
    assertThat(after.getResourceBody()).isEqualTo(bodyBefore);
    assertThat(after.getTerminatedAt()).isEqualTo(terminatedAtBefore);
    assertThat(versionSnapshot(id)).isEqualTo(versionsBefore);
    assertThat(internalOutboxIds(id)).isEqualTo(outboxBefore);
    assertThat(deleteEventRows(subscription)).isEqualTo(1);
    String getAfter =
        mockMvc
            .perform(get(ROUTE + id).with(user("tester").roles("DEVOPS")))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(getAfter).isEqualTo(getBefore);
  }

  @Test
  void repeatDeleteOfTerminatedDraftWithMatchingIfMatchReturns409AlreadyTerminated()
      throws Exception {
    String id = create(DRAFT_REQUEST);
    String terminatedEtag = terminateOnce(id);

    mockMvc
        .perform(
            delete(ROUTE + id)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", terminatedEtag))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"))
        .andExpect(jsonPath("$.reason").value("INTENT_ALREADY_TERMINATED"));
  }

  @Test
  void repeatDeleteWithMissingIfMatchReturns428NotConflict() throws Exception {
    // CONTROL for precedence (If-Match first): passes today and must keep passing.
    String id = create(ADMISSION_REQUEST);
    terminateOnce(id);

    mockMvc
        .perform(delete(ROUTE + id).with(user("tester").roles("DEVOPS")))
        .andExpect(status().is(428))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"));
  }

  @Test
  void repeatDeleteWithStaleIfMatchReturns412NotConflict() throws Exception {
    // CONTROL for precedence (If-Match first): passes today and must keep passing.
    String id = create(ADMISSION_REQUEST);
    String staleEtag = intentRepository.findById(id).orElseThrow().getEtag();
    terminateOnce(id);

    mockMvc
        .perform(
            delete(ROUTE + id).with(user("tester").roles("DEVOPS")).header("If-Match", staleEtag))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"));
  }

  @Test
  void controlFirstDeleteOfAcknowledgedIntentReturns202Terminated() throws Exception {
    String id = create(ADMISSION_REQUEST);
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(delete(ROUTE + id).with(user("tester").roles("DEVOPS")).header("If-Match", etag))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.lifecycleStatus").value("Terminated"));
  }

  @Test
  void controlFirstDeleteOfDraftIntentReturns202Terminated() throws Exception {
    String id = create(DRAFT_REQUEST);
    String etag = intentRepository.findById(id).orElseThrow().getEtag();

    mockMvc
        .perform(delete(ROUTE + id).with(user("tester").roles("DEVOPS")).header("If-Match", etag))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.lifecycleStatus").value("Terminated"));
  }
}
