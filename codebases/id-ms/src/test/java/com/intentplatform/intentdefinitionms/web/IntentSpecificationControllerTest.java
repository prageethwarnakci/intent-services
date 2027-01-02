package com.intentplatform.intentdefinitionms.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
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

import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.CallbackUrlValidator;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecordRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRepository;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationViewService;
import com.intentplatform.intentdefinitionms.persistence.NaasMajorTrack;
import com.intentplatform.intentdefinitionms.persistence.NaasMajorTrackRepository;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import java.math.BigInteger;
import java.net.InetAddress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-create;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSpecificationControllerTest {

  @Autowired private MockMvc mockMvc;

  @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Autowired private IntentSpecificationRecordRepository repository;

  @Autowired private NaasMajorTrackRepository trackRepository;

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  @Autowired private IdMsAuditRepository auditRepository;

  @MockitoSpyBean private IntentSpecificationViewService viewServiceSpy;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  @BeforeEach
  void clearRepository() {
    repository.deleteAll();
    trackRepository.deleteAll();
    subscriptionRepository.deleteAll();
  }

  // The hub subscription fixtures below use https://ime.example.com/... callbacks that CallbackUrl
  // Validator's fail-closed DNS guard would otherwise need to resolve for real. Stub only that one
  // fixture hostname to a safe public-looking address and delegate every other hostname (e.g. the
  // private/local-network negative-path fixtures) to the platform resolver, so this test proves the
  // validation logic still runs -- not that it has been bypassed.
  @BeforeEach
  void stubCallbackHostnameResolution() throws Exception {
    when(hostnameResolver.resolve(anyString()))
        .thenAnswer(
            invocation -> {
              String hostname = invocation.getArgument(0);
              return "ime.example.com".equals(hostname)
                  ? new InetAddress[] {InetAddress.getByName("203.0.113.10")}
                  : InetAddress.getAllByName(hostname);
            });
  }

  @Test
  void createDraftPersistsNewDraftResource() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "hospital-surgical-slice-spec",
                                  "name": "Hospital Surgical Slice Intent Specification",
                                  "description": "Definition-time specification",
                                  "isBundle": false,
                                  "@type": "IntentSpecification",
                                  "@baseType": "EntitySpecification"
                                }
                                """)))
        .andExpect(status().isCreated())
        .andExpect(
            header()
                .string(
                    "Location",
                    org.hamcrest.Matchers.startsWith(
                        "/intentManagement/v5/intentSpecification/draft/id-draft-hospital-surgical-slice-spec-")))
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().exists("Last-Modified"))
        .andExpect(
            header()
                .string(
                    "ETag",
                    org.hamcrest.Matchers.startsWith("\"id-draft-hospital-surgical-slice-spec-")))
        .andExpect(jsonPath("$.id").value("ispec-hospital-surgical-slice-spec"))
        .andExpect(jsonPath("$.specKey").value("hospital-surgical-slice-spec"))
        .andExpect(
            jsonPath("$.draftId")
                .value(org.hamcrest.Matchers.startsWith("id-draft-hospital-surgical-slice-spec-")))
        .andExpect(jsonPath("$.lifecycleStatus").value("DRAFT"))
        .andExpect(
            jsonPath("$.href")
                .value(
                    org.hamcrest.Matchers.startsWith(
                        "/intentManagement/v5/intentSpecification/draft/id-draft-hospital-surgical-slice-spec-")))
        .andExpect(jsonPath("$._links.self.method").value("GET"))
        .andExpect(jsonPath("$._links.activate.method").value("PATCH"));

    IntentSpecificationRecord saved =
        repository.findBySpecKeyOrderByCreatedAtAsc("hospital-surgical-slice-spec").stream()
            .findFirst()
            .orElseThrow();

    assertThat(saved.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.DRAFT);
    assertThat(saved.getSpecId()).isEqualTo("ispec-hospital-surgical-slice-spec");
    assertThat(saved.getDraftId()).startsWith("id-draft-hospital-surgical-slice-spec-");
    assertThat(saved.getResourceBody()).contains("\"lifecycleStatus\":\"DRAFT\"");
  }

  @Test
  void createDraftPersistsIncomingCorrelationIdOnAuditRecord() throws Exception {
    String correlationId = "test-audit-correlation-id";

    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .header(CorrelationIdFilter.HEADER_NAME, correlationId)
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "correlation-audit-spec",
                                  "name": "Correlation Audit Intent Specification",
                                  "description": "Definition-time specification",
                                  "isBundle": false,
                                  "@type": "IntentSpecification",
                                  "@baseType": "EntitySpecification"
                                }
                                """)))
        .andExpect(status().isCreated());

    IntentSpecificationRecord saved =
        repository.findBySpecKeyOrderByCreatedAtAsc("correlation-audit-spec").stream()
            .findFirst()
            .orElseThrow();

    assertThat(auditRepository.findAll())
        .anyMatch(
            record ->
                saved.getDraftId().equals(record.getResourceId())
                    && correlationId.equals(record.getCorrelationId()));
  }

  @Test
  void createDraftDefaultsIsBundleToFalseWhenOmitted() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "bundle-default-spec",
                                  "name": "Bundle Default Spec",
                                  "description": "Definition-time specification"
                                }
                                """)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.isBundle").value(false));
  }

  @Test
  void createDraftRejectsInvalidGovernedPayloadWith422() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "invalid-payload-spec",
                                  "name": "Invalid Payload",
                                  "targetEntitySchema": {
                                    "@schemaLocation": "https://ime.example.com/schema.json",
                                    "schemaHash": "sha256:REPLACE_WITH_PUBLISHED_SCHEMA_HASH"
                                  },
                                  "intentBehaviour": {
                                    "category": "BROKEN"
                                  }
                                }
                                """)))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.reason").value("VALIDATION_FAILED"));
  }

  // Gap 6 decision 7 / ID-AC-002: a parseable body missing the mandatory specKey is a field-rule
  // failure (422 VALIDATION_FAILED), consistent with the payload validator, not a 400.
  @Test
  void createDraftWithoutSpecKeyIs422ValidationFailed() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(NaasFixtures.completeCreate(jdbc, "{\"name\": \"No specKey\"}")))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.status").value(422));
  }

  @Test
  void createDraftWithBlankSpecKeyIs422ValidationFailed() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc, "{\"specKey\": \"  \", \"name\": \"Blank specKey\"}")))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void createDraftWithEmptyBodyStaysBadRequest() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(NaasFixtures.completeCreate(jdbc, "")))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  @Test
  void invalidLimitTypeUsesGovernedBadRequestContract() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("limit", "not-a-number"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  @Test
  void malformedJsonUsesGovernedBadRequestContract() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(NaasFixtures.completeCreate(jdbc, "{\"specKey\": ")))
        .andExpect(status().isBadRequest())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
        .andExpect(jsonPath("$.reason").value("BAD_REQUEST"))
        .andExpect(jsonPath("$.status").value(400));
  }

  @Test
  void invalidPaginationTypeUsesGovernedBadRequestContract() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", "not-a-number"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  @Test
  void createDraftSupportsFieldsProjection() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("fields", "id,href,specKey,draftId,lifecycleStatus")
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "projected-create-spec",
                                  "name": "Projected Create Spec",
                                  "description": "Projection coverage"
                                }
                                """)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("ispec-projected-create-spec"))
        .andExpect(jsonPath("$.specKey").value("projected-create-spec"))
        .andExpect(
            jsonPath("$.draftId")
                .value(org.hamcrest.Matchers.startsWith("id-draft-projected-create-spec-")))
        .andExpect(jsonPath("$.lifecycleStatus").value("DRAFT"))
        .andExpect(jsonPath("$.name").doesNotExist())
        .andExpect(jsonPath("$._links").doesNotExist());
  }

  @Test
  void createDraftReusesActiveLineageWhenAvailable() throws Exception {
    IntentSpecificationRecord active =
        new IntentSpecificationRecord(
            "ispec-shared-lineage",
            "shared-spec-key",
            "draft-existing",
            "1.0",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-shared-lineage",
            "draft-existing",
            "{\"specKey\":\"shared-spec-key\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("shared-spec-key"),
            BigInteger.ONE);
    repository.save(active);
    trackRepository.save(
        new NaasMajorTrack(
            "ispec-shared-lineage",
            "shared-spec-key",
            NaasFixtures.naasIdFor("shared-spec-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "shared-spec-key",
                                  "name": "Shared lineage draft"
                                }
                                """)))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value("ispec-shared-lineage"))
        .andExpect(jsonPath("$.specKey").value("shared-spec-key"))
        .andExpect(
            jsonPath("$.draftId")
                .value(org.hamcrest.Matchers.startsWith("id-draft-shared-spec-key-")));
  }

  @Test
  void createDraftDoesNotDeduplicateRepeatedIdenticalRequests() throws Exception {
    String identicalBody =
        """
                    {
                      "specKey": "repeated-create-spec",
                      "name": "Repeated Create Spec",
                      "description": "Definition-time specification"
                    }
                    """;

    String firstDraftId =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(NaasFixtures.completeCreate(jdbc, identicalBody)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getHeader("Location");

    String secondDraftId =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(NaasFixtures.completeCreate(jdbc, identicalBody)))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getHeader("Location");

    assertThat(firstDraftId).isNotNull();
    assertThat(secondDraftId).isNotNull();
    assertThat(secondDraftId).isNotEqualTo(firstDraftId);
    assertThat(repository.findBySpecKeyOrderByCreatedAtAsc("repeated-create-spec")).hasSize(2);
  }

  @Test
  void retrieveByIdReturnsCurrentActiveSpecification() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-retrieve-001",
            "retrieve-spec-key",
            "draft-retrieve-001",
            "3.2",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-retrieve-001",
            "draft-retrieve-001",
            "{\"name\":\"Retrieve Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("retrieve-spec-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/ispec-retrieve-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(
            header()
                .string(
                    "Content-Location",
                    "/intentManagement/v5/intentSpecification/ispec-retrieve-001?version=3.2"))
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.id").value("ispec-retrieve-001"))
        .andExpect(jsonPath("$.version").value("3.2"))
        .andExpect(jsonPath("$.lifecycleStatus").value("ACTIVE"))
        .andExpect(
            jsonPath("$.href")
                .value("/intentManagement/v5/intentSpecification/ispec-retrieve-001?version=3.2"))
        // id_ms_specification.md #7.3: success response on GET /intentSpecification/{id} must
        // include _links.self / collection / retire / createNewVersion.
        .andExpect(jsonPath("$._links.self.method").value("GET"))
        .andExpect(
            jsonPath("$._links.self.href")
                .value("/intentManagement/v5/intentSpecification/ispec-retrieve-001?version=3.2"))
        .andExpect(
            jsonPath("$._links.collection.href").value("/intentManagement/v5/intentSpecification"))
        .andExpect(jsonPath("$._links.retire.method").value("DELETE"))
        .andExpect(jsonPath("$._links.createNewVersion.method").value("POST"));
  }

  @Test
  void retrieveByIdSupportsFieldsProjectionAndUsesPersistedEtag() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-retrieve-fields-001",
            "retrieve-fields-key",
            "draft-retrieve-fields-001",
            "3.2",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-retrieve-fields-001",
            "intent-spec-ispec-retrieve-fields-001-v3.2-r9",
            "{\"name\":\"Retrieve Fields Spec\",\"description\":\"Projected\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("retrieve-fields-key"),
            BigInteger.ONE));

    var unprojected =
        mockMvc
            .perform(
                get("/intentManagement/v5/intentSpecification/ispec-retrieve-fields-001")
                    .with(user("tester").roles("DEVOPS")))
            .andExpect(status().isOk())
            .andReturn();
    String expectedContentLocation = unprojected.getResponse().getHeader("Content-Location");
    String expectedLastModified = unprojected.getResponse().getHeader("Last-Modified");
    assertThat(expectedContentLocation)
        .isEqualTo(
            "/intentManagement/v5/intentSpecification/ispec-retrieve-fields-001?version=3.2");
    assertThat(expectedLastModified).isNotBlank();

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/ispec-retrieve-fields-001")
                .with(user("tester").roles("DEVOPS"))
                .param("fields", "id,name"))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"intent-spec-ispec-retrieve-fields-001-v3.2-r9\""))
        .andExpect(jsonPath("$.id").value("ispec-retrieve-fields-001"))
        .andExpect(jsonPath("$.name").value("Retrieve Fields Spec"))
        .andExpect(jsonPath("$.description").doesNotExist())
        .andExpect(jsonPath("$.href").doesNotExist())
        // Task 102: these headers must reflect the full record even when the response body is
        // projected down to a subset of fields that excludes href/lastUpdate/etc.
        .andExpect(header().string("Content-Location", expectedContentLocation))
        .andExpect(header().string("Last-Modified", expectedLastModified));
  }

  @Test
  void listSpecificationsReturnsLightweightSummariesWithPaginationHeaders() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-list-001",
            "list-active-key",
            "draft-list-001",
            "1.0",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-list-001",
            "draft-list-001",
            """
                        {
                          "name": "List Active",
                          "isBundle": false,
                          "validFor": {
                            "startDateTime": "2026-07-12T00:00:00Z"
                          },
                          "relatedParty": [],
                          "@type": "IntentSpecification",
                          "@baseType": "EntitySpecification"
                        }
                        """,
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("list-active-key"),
            BigInteger.ONE));
    repository.save(
        new IntentSpecificationRecord(
            "ispec-list-002",
            "list-draft-key",
            "draft-list-002",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            "ispec-list-002",
            "draft-list-002",
            """
                        {
                          "name": "List Draft",
                          "isBundle": true,
                          "@type": "IntentSpecification",
                          "@baseType": "EntitySpecification"
                        }
                        """,
            java.time.Instant.parse("2026-07-12T01:00:00Z"),
            null,
            NaasFixtures.naasIdFor("list-draft-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", "0")
                .param("limit", "10"))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("X-Total-Count", "2"))
        .andExpect(header().string("X-Result-Count", "2"))
        .andExpect(
            header().string("Cache-Control", org.hamcrest.Matchers.containsString("private")))
        .andExpect(jsonPath("$[0].id").value("ispec-list-001"))
        .andExpect(
            jsonPath("$[0].href")
                .value("/intentManagement/v5/intentSpecification/ispec-list-001?version=1.0"))
        .andExpect(jsonPath("$[0].specKey").value("list-active-key"))
        .andExpect(jsonPath("$[0].name").value("List Active"))
        .andExpect(jsonPath("$[0].draftId").doesNotExist())
        .andExpect(jsonPath("$[0].specCharacteristic").doesNotExist())
        .andExpect(jsonPath("$[0]._links.self.method").value("GET"))
        .andExpect(
            jsonPath("$[0]._links.collection.href")
                .value("/intentManagement/v5/intentSpecification"))
        .andExpect(jsonPath("$[1].id").value("ispec-list-002"))
        .andExpect(
            jsonPath("$[1].href")
                .value("/intentManagement/v5/intentSpecification/draft/draft-list-002"))
        .andExpect(jsonPath("$[1].draftId").doesNotExist())
        .andExpect(jsonPath("$[1]._links.activate.method").value("PATCH"));
  }

  // ID-AC-017: X-Total-Count is the total matching records and X-Result-Count the records in the
  // page, so a partial window (offset > 0 with limit larger than the remainder) must not lower the
  // total to the page size.
  private int seedDraftsForPartialWindow(int count) {
    for (int i = 1; i <= count; i++) {
      repository.save(
          new IntentSpecificationRecord(
              "ispec-window-00" + i,
              "window-key-" + i,
              "draft-window-00" + i,
              NaasFixtures.orFreshVersion(null),
              SpecificationLifecycleStatus.DRAFT,
              "ispec-window-00" + i,
              "draft-window-00" + i,
              "{\"name\":\"Window " + i + "\"}",
              java.time.Instant.parse("2026-07-12T00:00:00Z").plusSeconds(i),
              null,
              NaasFixtures.naasIdFor("window-key-" + i),
              BigInteger.ONE));
    }
    return (int) repository.count();
  }

  private void assertListCounts(int offset, int limit, long expectedTotal, long expectedResult)
      throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .header("Cache-Control", "no-cache")
                .param("offset", String.valueOf(offset))
                .param("limit", String.valueOf(limit)))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Total-Count", String.valueOf(expectedTotal)))
        .andExpect(header().string("X-Result-Count", String.valueOf(expectedResult)));
  }

  @Test
  void listPartialWindowKeepsTheTrueTotalWhenOffsetPlusLimitExceedsIt_IdAc017() throws Exception {
    int total = seedDraftsForPartialWindow(3);

    assertListCounts(1, 5, total, total - 1);
    assertListCounts(2, 5, total, total - 2);
  }

  @Test
  void listWindowsThatAlreadyReportTheTrueTotalStayCorrect_IdAc017() throws Exception {
    int total = seedDraftsForPartialWindow(3);

    assertListCounts(0, 5, total, total);
    assertListCounts(total, 5, total, 0);
    assertListCounts(1, 2, total, 2);
  }

  @Test
  void cachedPartialWindowServesTheSameTrueTotalAsTheColdRead_IdAc017() throws Exception {
    int total = seedDraftsForPartialWindow(3);

    // cold read (no-cache compiles from the source and refreshes the entry)
    assertListCounts(1, 5, total, total - 1);
    org.mockito.Mockito.clearInvocations(viewServiceSpy);
    // warm read: served from the read cache, so the stored total must be the true one
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", "1")
                .param("limit", "5"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Total-Count", String.valueOf(total)))
        .andExpect(header().string("X-Result-Count", String.valueOf(total - 1)));

    // a cache hit never reaches the source of truth
    org.mockito.Mockito.verify(viewServiceSpy, org.mockito.Mockito.never())
        .listSpecifications(
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.anyInt(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
  }

  @Test
  void listSpecificationsRejectsNegativeOffset() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", "-1")
                .param("limit", "10"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void listSpecificationsRejectsNonPositiveLimit() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", "0")
                .param("limit", "0"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void listSpecificationsRejectsAnOffsetLimitCombinationThatWouldOverflow() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", String.valueOf(Integer.MAX_VALUE))
                .param("limit", "20"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void listSpecificationsRejectsAWindowLargerThanTheDocumentedMaximum() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("offset", "4990")
                .param("limit", "20"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void listSpecificationsSupportsFilteringAndFieldsProjection() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    NaasFixtures.completeCreate(
                        jdbc,
                        """
                                {
                                  "specKey": "filter-key",
                                  "name": "Filter Draft",
                                  "description": "Specification used for filtered list coverage",
                                  "isBundle": false
                                }
                                """)))
        .andExpect(status().isCreated());

    repository.save(
        new IntentSpecificationRecord(
            "ispec-filter-002",
            "other-key",
            "draft-filter-002",
            "2.0",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-filter-002",
            "draft-filter-002",
            "{\"name\":\"Other Active\",\"isBundle\":true}",
            java.time.Instant.parse("2026-07-12T03:00:00Z"),
            null,
            NaasFixtures.naasIdFor("other-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .param("lifecycleStatus", "DRAFT")
                .param("name", "Filter Draft")
                .param("fields", "id,href,specKey,name,version,lifecycleStatus,_links"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Total-Count", "1"))
        .andExpect(header().string("X-Result-Count", "1"))
        .andExpect(jsonPath("$[0].name").value("Filter Draft"))
        .andExpect(jsonPath("$[0].lifecycleStatus").value("DRAFT"))
        .andExpect(jsonPath("$[0].draftId").doesNotExist())
        .andExpect(jsonPath("$[0]._links.activate.method").value("PATCH"));
  }

  @Test
  void retrieveByIdWithVersionQueryReturnsRequestedVersion() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-versioned-001",
            "versioned-spec-key",
            "draft-versioned-001",
            "1",
            SpecificationLifecycleStatus.RETIRED,
            "ispec-versioned-001",
            "draft-versioned-001",
            "{\"name\":\"Version 1\"}",
            java.time.Instant.parse("2026-07-11T00:00:00Z"),
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            NaasFixtures.naasIdFor("versioned-spec-key"),
            BigInteger.ONE));
    repository.save(
        new IntentSpecificationRecord(
            "ispec-versioned-001",
            "versioned-spec-key",
            "draft-versioned-002",
            "2",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-versioned-001",
            "draft-versioned-002",
            "{\"name\":\"Version 2\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("versioned-spec-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/ispec-versioned-001")
                .with(user("tester").roles("DEVOPS"))
                .param("version", "1"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(jsonPath("$.id").value("ispec-versioned-001"))
        .andExpect(jsonPath("$.version").value("1"))
        .andExpect(jsonPath("$.lifecycleStatus").value("RETIRED"))
        .andExpect(
            jsonPath("$.href")
                .value("/intentManagement/v5/intentSpecification/ispec-versioned-001?version=1"))
        .andExpect(
            jsonPath("$._links.self.href")
                .value("/intentManagement/v5/intentSpecification/ispec-versioned-001?version=1"));
  }

  @Test
  void retrieveByDraftIdReturnsDraftCandidateBeforeActivation() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-draft-001",
            "draft-spec-key",
            "draft-001",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            "ispec-draft-001",
            "draft-001",
            "{\"name\":\"Draft Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("draft-spec-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/draft/draft-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(
            header()
                .string(
                    "Content-Location", "/intentManagement/v5/intentSpecification/draft/draft-001"))
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.id").value("ispec-draft-001"))
        .andExpect(jsonPath("$.draftId").value("draft-001"))
        .andExpect(jsonPath("$.lifecycleStatus").value("DRAFT"))
        .andExpect(jsonPath("$._links.patch.method").value("PATCH"))
        .andExpect(jsonPath("$._links.activate.method").value("PATCH"));
  }

  @Test
  void retrieveByDraftIdSupportsFieldsProjectionAndUsesPersistedEtag() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-draft-fields-001",
            "draft-fields-key",
            "draft-fields-001",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            "ispec-draft-fields-001",
            "draft-fields-001-r7",
            "{\"name\":\"Draft Fields Spec\",\"description\":\"Projected\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("draft-fields-key"),
            BigInteger.ONE));

    var unprojected =
        mockMvc
            .perform(
                get("/intentManagement/v5/intentSpecification/draft/draft-fields-001")
                    .with(user("tester").roles("DEVOPS")))
            .andExpect(status().isOk())
            .andReturn();
    String expectedContentLocation = unprojected.getResponse().getHeader("Content-Location");
    String expectedLastModified = unprojected.getResponse().getHeader("Last-Modified");
    assertThat(expectedContentLocation)
        .isEqualTo("/intentManagement/v5/intentSpecification/draft/draft-fields-001");
    assertThat(expectedLastModified).isNotBlank();

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/draft/draft-fields-001")
                .with(user("tester").roles("DEVOPS"))
                .param("fields", "id,draftId,name"))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"draft-fields-001-r7\""))
        .andExpect(jsonPath("$.id").value("ispec-draft-fields-001"))
        .andExpect(jsonPath("$.draftId").value("draft-fields-001"))
        .andExpect(jsonPath("$.name").value("Draft Fields Spec"))
        .andExpect(jsonPath("$.description").doesNotExist())
        .andExpect(jsonPath("$.href").doesNotExist())
        // Task 102: these headers must reflect the full record even when the response body is
        // projected down to a subset of fields that excludes href/lastUpdate/etc.
        .andExpect(header().string("Content-Location", expectedContentLocation))
        .andExpect(header().string("Last-Modified", expectedLastModified));
  }

  @Test
  void retrieveByDraftIdReturnsOfficialVersionAfterActivation() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-draft-002",
            "draft-provenance-key",
            "draft-002",
            "2",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-draft-002",
            "draft-002",
            "{\"name\":\"Activated Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("draft-provenance-key"),
            BigInteger.ONE));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/draft/draft-002")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(
            header()
                .string(
                    "Content-Location",
                    "/intentManagement/v5/intentSpecification/ispec-draft-002?version=2"))
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.id").value("ispec-draft-002"))
        .andExpect(jsonPath("$.draftId").value("draft-002"))
        .andExpect(jsonPath("$.version").value("2"))
        .andExpect(jsonPath("$.lifecycleStatus").value("ACTIVE"))
        .andExpect(jsonPath("$._links.provenance.method").value("GET"))
        .andExpect(
            jsonPath("$._links.self.href")
                .value("/intentManagement/v5/intentSpecification/ispec-draft-002?version=2"))
        .andExpect(jsonPath("$._links.self.method").value("GET"))
        .andExpect(
            jsonPath("$._links.provenance.href")
                .value("/intentManagement/v5/intentSpecification/draft/draft-002"))
        .andExpect(jsonPath("$._links.official").doesNotExist())
        .andExpect(jsonPath("$._links.patch").doesNotExist());
  }

  @Test
  void retrieveByDraftIdReturnsNotFoundWhenDraftMissing() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/draft/missing-draft")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404))
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.reason").value("INTENT_SPECIFICATION_NOT_FOUND"))
        .andExpect(jsonPath("$.message").value("Specification not found: missing-draft"));
  }

  @Test
  void createSubscriptionPersistsAndReturnsLocationAndEtag() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification/hub")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "callback": "https://ime.example.com/listener/intentSpecification/events",
                                  "query": "eventType=IntentSpecificationStatusChangeEvent",
                                  "@type": "EventSubscription"
                                }
                                """))
        .andExpect(status().isCreated())
        .andExpect(
            header().string("Location", "/intentManagement/v5/intentSpecification/hub/sub-001"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("ETag", "\"subscription-sub-001-v1\""))
        .andExpect(jsonPath("$.id").value("sub-001"))
        .andExpect(
            jsonPath("$.callback")
                .value("https://ime.example.com/listener/intentSpecification/events"))
        .andExpect(jsonPath("$.query").value("eventType=IntentSpecificationStatusChangeEvent"))
        .andExpect(jsonPath("$._links.self.method").value("GET"))
        .andExpect(jsonPath("$._links.delete.method").value("DELETE"));

    assertThat(subscriptionRepository.findBySubscriptionId("sub-001")).isPresent();
  }

  @Test
  void createSubscriptionAllowsOmittedQueryAndRejectsUnsupportedFilters() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification/hub")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "callback": "https://ime.example.com/listener/all-events",
                                  "@type": "EventSubscription"
                                }
                                """))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.query").doesNotExist());

    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification/hub")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "callback": "https://ime.example.com/listener/events",
                                  "query": "eventType=UnsupportedEvent"
                                }
                                """))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
  }

  @Test
  void createSubscriptionRejectsPrivateProductionCallback() throws Exception {
    mockMvc
        .perform(
            post("/intentManagement/v5/intentSpecification/hub")
                .with(user("tester").roles("DEVOPS"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "callback": "https://127.0.0.1/listener/events"
                                }
                                """))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value("callback must be an allowed subscriber HTTPS URL"));
  }

  @Test
  void retrieveSubscriptionReturnsCreatedSubscription() throws Exception {
    subscriptionRepository.save(
        new com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord(
            "sub-001",
            "https://ime.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationStatusChangeEvent",
            "subscription-sub-001-v1",
            "{\"id\":\"sub-001\",\"callback\":\"https://ime.example.com/listener/intentSpecification/events\",\"query\":\"eventType=IntentSpecificationStatusChangeEvent\"}"));

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/hub/sub-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("ETag", "\"subscription-sub-001-v1\""))
        .andExpect(jsonPath("$.id").value("sub-001"))
        .andExpect(
            jsonPath("$.callback")
                .value("https://ime.example.com/listener/intentSpecification/events"))
        .andExpect(jsonPath("$.query").value("eventType=IntentSpecificationStatusChangeEvent"))
        .andExpect(jsonPath("$.creationDate").exists())
        .andExpect(jsonPath("$.lastUpdate").exists())
        .andExpect(jsonPath("$._links.delete.method").value("DELETE"));
  }

  @Test
  void deleteSubscriptionMarksRecordDeletedWhenIfMatchMatches() throws Exception {
    subscriptionRepository.save(
        new com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord(
            "sub-001",
            "https://ime.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationStatusChangeEvent",
            "subscription-sub-001-v1",
            "{\"id\":\"sub-001\"}"));

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/hub/sub-001")
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "\"subscription-sub-001-v1\""))
        .andExpect(status().isNoContent())
        .andExpect(header().string("X-Platform-Extension", "true"));

    assertThat(subscriptionRepository.findBySubscriptionId("sub-001").orElseThrow().getDeletedAt())
        .isNotNull();
  }

  @Test
  void deleteSubscriptionRequiresIfMatch() throws Exception {
    subscriptionRepository.save(
        new com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord(
            "sub-001",
            "https://ime.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationStatusChangeEvent",
            "subscription-sub-001-v1",
            "{\"id\":\"sub-001\"}"));

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/hub/sub-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isPreconditionRequired())
        .andExpect(jsonPath("$.status").value(428))
        .andExpect(jsonPath("$.code").value("PRECONDITION_REQUIRED"))
        .andExpect(jsonPath("$.reason").value("IF_MATCH_REQUIRED"))
        .andExpect(
            jsonPath("$.message").value("The If-Match header is required for this operation."));
  }

  @Test
  void deleteSubscriptionRejectsStaleIfMatch() throws Exception {
    subscriptionRepository.save(
        new com.intentplatform.intentdefinitionms.persistence.IntentSpecificationSubscriptionRecord(
            "sub-001",
            "https://ime.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationStatusChangeEvent",
            "subscription-sub-001-v1",
            "{\"id\":\"sub-001\"}"));

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/hub/sub-001")
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "\"subscription-sub-001-v9\""))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.status").value(412))
        .andExpect(jsonPath("$.code").value("PRECONDITION_FAILED"))
        .andExpect(jsonPath("$.reason").value("ETAG_MISMATCH"))
        .andExpect(
            jsonPath("$.message")
                .value(
                    "The supplied If-Match header does not match the current resource representation."));
  }

  @Test
  void draftCanBeActivatedAndThenRetired() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "lifecycle-spec-key",
                                  "name": "Lifecycle Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("lifecycle-spec-key").stream()
            .findFirst()
            .orElseThrow();
    String draftId = created.getDraftId();
    String createEtag = createResult.getResponse().getHeader("ETag");

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + draftId)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createEtag)
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "lifecycle-spec-key",
                                  "name": "Lifecycle Spec",
                                  "lifecycleStatus": "ACTIVE",
                                  "specCharacteristic": [
                                    {
                                      "id": "context",
                                      "name": "context"
                                    }
                                  ],
                                  "expressionSpecification": {
                                    "expressionLanguage": "JSON-LD",
                                    "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
                                  },
                                  "targetEntitySchema": {
                                    "@schemaLocation": "https://ime.example.com/schema.json",
                                    "schemaHash": "sha256:abcdef"
                                  }
                                }
                                """))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(
            header()
                .string(
                    "Content-Location",
                    "/intentManagement/v5/intentSpecification/"
                        + created.getSpecId()
                        + "?version=v1.0.0"))
        .andExpect(header().exists("Last-Modified"))
        .andExpect(jsonPath("$.lifecycleStatus").value("ACTIVE"))
        .andExpect(jsonPath("$.version").isNotEmpty())
        // id_ms_specification.md #11.3: the activation success response must include _links, not
        // the empty/removed set IntentSpecificationLifecycleService currently returns.
        .andExpect(jsonPath("$._links.self.method").value("GET"))
        .andExpect(
            jsonPath("$._links.self.href")
                .value(
                    "/intentManagement/v5/intentSpecification/"
                        + created.getSpecId()
                        + "?version=v1.0.0"))
        .andExpect(
            jsonPath("$._links.collection.href").value("/intentManagement/v5/intentSpecification"))
        .andExpect(jsonPath("$._links.createNewVersion.method").value("POST"));

    IntentSpecificationRecord active = repository.findByDraftId(draftId).orElseThrow();

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/" + active.getSpecId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", active.getEtag()))
        .andExpect(status().isNoContent())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"));

    IntentSpecificationRecord retired = repository.findByDraftId(draftId).orElseThrow();
    assertThat(retired.getLifecycleStatus()).isEqualTo(SpecificationLifecycleStatus.RETIRED);
  }

  @Test
  void busopsCanPatchDraftMetadataButCannotActivateIt() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("BUSOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "busops-patch-auth-key",
                                  "name": "Busops Patch Auth Spec",
                                  "specCharacteristic": [{"id":"context","name":"context"}],
                                  "expressionSpecification": {
                                    "expressionLanguage": "JSON-LD",
                                    "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
                                  },
                                  "targetEntitySchema": {
                                    "@schemaLocation": "https://ime.example.com/schema.json"
                                  }
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("busops-patch-auth-key").stream()
            .findFirst()
            .orElseThrow();

    var patchResult =
        mockMvc
            .perform(
                patch("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                    .with(user("tester").roles("BUSOPS"))
                    .header("If-Match", createResult.getResponse().getHeader("ETag"))
                    .contentType("application/merge-patch+json")
                    .content("{\"description\":\"Allowed busops draft edit\"}"))
            .andExpect(status().isOk())
            .andReturn();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("BUSOPS"))
                .header("If-Match", patchResult.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content("{\"lifecycleStatus\":\"ACTIVE\"}"))
        .andExpect(status().isForbidden());

    assertThat(repository.findByDraftId(created.getDraftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
  }

  @Test
  void busopsCannotActivateDraftThroughPut() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("BUSOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "busops-put-auth-key",
                                  "name": "Busops Put Auth Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("busops-put-auth-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("BUSOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "busops-put-auth-key",
                                  "name": "Busops Put Auth Spec",
                                  "lifecycleStatus": "ACTIVE"
                                }
                                """))
        .andExpect(status().isForbidden());

    assertThat(repository.findByDraftId(created.getDraftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
  }

  @Test
  void busopsCallerIsRejectedWhenLifecycleStatusIsResubmittedAsNoOpThroughPut() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("BUSOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "busops-put-noop-key",
                                  "name": "Busops Put Noop Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("busops-put-noop-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("BUSOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "busops-put-noop-key",
                                  "name": "Busops Put Noop Spec",
                                  "lifecycleStatus": "DRAFT"
                                }
                                """))
        .andExpect(status().isForbidden());

    assertThat(repository.findByDraftId(created.getDraftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
  }

  @Test
  void busopsCallerIsRejectedWhenLifecycleStatusIsResubmittedAsNoOpThroughPatch() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("BUSOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "busops-patch-noop-key",
                                  "name": "Busops Patch Noop Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("busops-patch-noop-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("BUSOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content("{\"lifecycleStatus\":\"DRAFT\"}"))
        .andExpect(status().isForbidden());

    assertThat(repository.findByDraftId(created.getDraftId()).orElseThrow().getLifecycleStatus())
        .isEqualTo(SpecificationLifecycleStatus.DRAFT);
  }

  @Test
  // The name is kept for the traceability record; the test asserts that a retired-only specKey
  // restarts at the next major and never has two ACTIVE rows.
  void retiredOnlyLineageCannotProduceTwoActiveIdsForOneSpecKey() throws Exception {
    // A RETIRED row and no ACTIVE row make the track fully retired: a new create uses a new naasId
    // and the next major, and opens a new track with its own id. Two drafts of that track never
    // leave two ACTIVE rows, and a draft of a further major cannot be activated while it is ACTIVE.
    trackRepository.save(
        new NaasMajorTrack(
            "ispec-retired-history",
            "retired-only-key",
            NaasFixtures.naasIdFor("retired-only-key"),
            BigInteger.ONE));
    repository.save(
        new IntentSpecificationRecord(
            "ispec-retired-history",
            "retired-only-key",
            "draft-retired-history",
            "1",
            SpecificationLifecycleStatus.RETIRED,
            "ispec-retired-history",
            "etag-retired",
            "{\"name\":\"Retired history\"}",
            java.time.Instant.parse("2026-07-10T00:00:00Z"),
            java.time.Instant.parse("2026-07-11T00:00:00Z"),
            NaasFixtures.naasIdFor("retired-only-key"),
            BigInteger.ONE));
    String payload =
        """
                {
                  "specKey":"retired-only-key",
                  "name":"New lineage candidate",
                  "specCharacteristic":[{"id":"context","name":"context"}],
                  "expressionSpecification":{"expressionLanguage":"JSON-LD","iri":"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"},
                  "targetEntitySchema":{"@schemaLocation":"https://ime.example.com/schema.json"}
                }
                """;
    var firstCreate =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(NaasFixtures.completeCreate(jdbc, payload)))
            .andExpect(status().isCreated())
            .andReturn();
    var secondCreate =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(NaasFixtures.completeCreate(jdbc, payload)))
            .andExpect(status().isCreated())
            .andReturn();
    String firstDraftId =
        com.jayway.jsonpath.JsonPath.read(
            firstCreate.getResponse().getContentAsString(), "$.draftId");
    String secondDraftId =
        com.jayway.jsonpath.JsonPath.read(
            secondCreate.getResponse().getContentAsString(), "$.draftId");

    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + firstDraftId)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", firstCreate.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content("{\"lifecycleStatus\":\"ACTIVE\"}"))
        .andExpect(status().isOk());

    IntentSpecificationRecord firstRow = repository.findByDraftId(firstDraftId).orElseThrow();
    IntentSpecificationRecord secondRow = repository.findByDraftId(secondDraftId).orElseThrow();
    assertThat(firstRow.getSpecId()).isNotEqualTo("ispec-retired-history");
    assertThat(secondRow.getSpecId()).isEqualTo(firstRow.getSpecId());
    assertThat(firstRow.getNaasMajorVersion()).isEqualTo(BigInteger.TWO);
    assertThat(firstRow.getVersion()).isEqualTo("v2.0.0");

    // The second draft of the same track supersedes the first: no conflict, no second ACTIVE row.
    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + secondDraftId)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", secondCreate.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content("{\"lifecycleStatus\":\"ACTIVE\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(secondRow.getVersion()));

    assertThat(
            repository.findBySpecKeyOrderByCreatedAtAsc("retired-only-key").stream()
                .filter(
                    record -> record.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
                .count())
        .isEqualTo(1);

    // A draft of a third major has its own id and is refused while the second major is ACTIVE.
    var thirdCreate =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        payload.replace(
                            "\"specKey\":\"retired-only-key\",",
                            "\"specKey\":\"retired-only-key\",\"naasId\":\""
                                + NaasFixtures.naasIdFor("retired-only-key", 3)
                                + "\",\"version\":\"v3.0.0\",")))
            .andExpect(status().isCreated())
            .andReturn();
    String thirdDraftId =
        com.jayway.jsonpath.JsonPath.read(
            thirdCreate.getResponse().getContentAsString(), "$.draftId");
    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + thirdDraftId)
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", thirdCreate.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content("{\"lifecycleStatus\":\"ACTIVE\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"))
        .andExpect(jsonPath("$.reason").value("SPEC_KEY_ACTIVE_LINEAGE_CONFLICT"));

    assertThat(
            repository.findBySpecKeyOrderByCreatedAtAsc("retired-only-key").stream()
                .filter(
                    record -> record.getLifecycleStatus() == SpecificationLifecycleStatus.ACTIVE)
                .count())
        .isEqualTo(1);
  }

  @Test
  void deleteDraftRemovesUnusedDraftWhenIfMatchMatches() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "delete-draft-spec-key",
                                  "name": "Delete Draft Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("delete-draft-spec-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag")))
        .andExpect(status().isNoContent())
        .andExpect(header().string("Content-Language", "en-AU"))
        .andExpect(header().string("X-Platform-Extension", "true"))
        .andExpect(header().string("Cache-Control", "no-store"));

    assertThat(repository.findByDraftId(created.getDraftId())).isEmpty();
  }

  @Test
  void deleteDraftRequiresIfMatchAndRejectsStaleValues() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "delete-draft-stale-spec-key",
                                  "name": "Delete Draft Stale Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("delete-draft-stale-spec-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isPreconditionRequired())
        .andExpect(jsonPath("$.status").value(428))
        .andExpect(
            jsonPath("$.message").value("The If-Match header is required for this operation."));

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "\"stale-etag\""))
        .andExpect(status().isPreconditionFailed())
        .andExpect(jsonPath("$.status").value(412))
        .andExpect(
            jsonPath("$.message")
                .value(
                    "The supplied If-Match header does not match the current resource representation."));
  }

  @Test
  void deleteDraftRejectsAnActiveSpecificationWithDeleteNotAllowed() throws Exception {
    assertDeleteDraftIsRefusedFor(SpecificationLifecycleStatus.ACTIVE, "active-delete-spec");
  }

  @Test
  void deleteDraftRejectsARetiredSpecificationWithDeleteNotAllowed() throws Exception {
    assertDeleteDraftIsRefusedFor(SpecificationLifecycleStatus.RETIRED, "retired-delete-spec");
  }

  private void assertDeleteDraftIsRefusedFor(SpecificationLifecycleStatus status, String specKey)
      throws Exception {
    IntentSpecificationRecord saved =
        repository.save(
            new IntentSpecificationRecord(
                "ispec-" + specKey,
                specKey,
                "draft-" + specKey,
                "1.0",
                status,
                "ispec-" + specKey,
                "etag-" + specKey,
                "{\"name\":\"Not Deletable\"}",
                java.time.Instant.parse("2026-07-12T00:00:00Z"),
                null,
                NaasFixtures.naasIdFor(specKey),
                BigInteger.ONE));

    mockMvc
        .perform(
            delete("/intentManagement/v5/intentSpecification/draft/" + saved.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", "\"" + saved.getEtag() + "\""))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("RESOURCE_IMMUTABLE"))
        // id_ms_specification.md #10.4: DELETE against an ACTIVE or RETIRED draft route resource
        // reports SPECIFICATION_DELETE_NOT_ALLOWED, not the #8.3 update-blocked reason, so the
        // reason must travel with the exception rather than be fixed by the error handler.
        .andExpect(jsonPath("$.reason").value("SPECIFICATION_DELETE_NOT_ALLOWED"));

    assertThat(repository.findByDraftId(saved.getDraftId())).isPresent();
    assertThat(auditRepository.findAll())
        .anyMatch(
            record ->
                saved.getDraftId().equals(record.getResourceId())
                    && "SPECIFICATION_DELETE_NOT_ALLOWED".equals(record.getReasonCode()));
  }

  @Test
  void draftPutOfIdenticalPayloadsIsStillAWriteWithANewEtag() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "idempotent-spec-key",
                                  "name": "Idempotent Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("idempotent-spec-key").stream()
            .findFirst()
            .orElseThrow();
    String draftId = created.getDraftId();
    String etag = createResult.getResponse().getHeader("ETag");

    var firstPut =
        mockMvc
            .perform(
                put("/intentManagement/v5/intentSpecification/draft/" + draftId)
                    .with(user("tester").roles("DEVOPS"))
                    .header("If-Match", etag)
                    .contentType("application/json")
                    .content(
                        """
                                {
                                  "specKey": "idempotent-spec-key",
                                  "name": "Idempotent Spec"
                                }
                                """))
            .andExpect(status().isOk())
            .andReturn();

    var secondPut =
        mockMvc
            .perform(
                put("/intentManagement/v5/intentSpecification/draft/" + draftId)
                    .with(user("tester").roles("DEVOPS"))
                    .header("If-Match", firstPut.getResponse().getHeader("ETag"))
                    .contentType("application/json")
                    .content(
                        """
                                {
                                  "specKey": "idempotent-spec-key",
                                  "name": "Idempotent Spec"
                                }
                                """))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(secondPut.getResponse().getHeader("ETag"))
        .isNotEqualTo(firstPut.getResponse().getHeader("ETag"));
  }

  @Test
  void putPerformsDeterministicFullReplacement() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "replace-semantics-key",
                                  "name": "Replace Semantics Spec",
                                  "description": "Original description",
                                  "relatedParty": [
                                    {
                                      "role": "Provider",
                                      "partyOrPartyRole": {
                                        "id": "mycsp"
                                      }
                                    }
                                  ]
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("replace-semantics-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "replace-semantics-key",
                                  "name": "Replace Semantics Spec"
                                }
                                """))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("Replace Semantics Spec"))
        .andExpect(jsonPath("$.description").doesNotExist())
        .andExpect(jsonPath("$.relatedParty").doesNotExist());
  }

  @Test
  void patchRejectsMaterialContractFields() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "patch-material-key",
                                  "name": "Patch Material Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("patch-material-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content(
                    """
                                {
                                  "expressionSpecification": {
                                    "expressionLanguage": "JSON-LD",
                                    "iri": "https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json"
                                  }
                                }
                                """))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
  }

  @Test
  void activationRequiresActiveProfile() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "active-profile-key",
                                  "name": "Active Profile Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("active-profile-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "active-profile-key",
                                  "name": "Active Profile Spec",
                                  "lifecycleStatus": "ACTIVE"
                                }
                                """))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(
            jsonPath("$.message")
                .value(
                    org.hamcrest.Matchers.containsString("expressionSpecification is required")));
  }

  @Test
  void draftMutationRejectsServerManagedFieldTampering() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "tamper-spec-key",
                                  "name": "Tamper Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("tamper-spec-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "tamper-spec-key",
                                  "name": "Tamper Spec",
                                  "href": "/tampered"
                                }
                                """))
        .andExpect(status().isBadRequest());
  }

  @Test
  void draftMutationRejectsInvalidLifecycleTransition() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "transition-spec-key",
                                  "name": "Transition Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("transition-spec-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(
                    "/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content(
                    """
                                {
                                  "lifecycleStatus": "RETIRED"
                                }
                                """))
        .andExpect(status().isConflict());
  }

  // D2b: replaceDraft/patchDraft must build the ETag response header from the value already
  // computed inside lifecycleService's own transaction (DraftUpdateOutcome.etag()), not via a
  // second, separately-racing viewService lookup after that transaction has already committed —
  // otherwise a concurrent write to the same draft between the two calls can
  // pair this caller's own response body with a different request's ETag (a lost-update setup).
  @Test
  void putDoesNotReReadEtagThroughASeparateViewServiceCall() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "d2b-put-key",
                                  "name": "D2b Put Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("d2b-put-key").stream()
            .findFirst()
            .orElseThrow();

    org.mockito.Mockito.clearInvocations(viewServiceSpy);

    mockMvc
        .perform(
            put("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/json")
                .content(
                    """
                                {
                                  "specKey": "d2b-put-key",
                                  "name": "D2b Put Spec Changed"
                                }
                                """))
        .andExpect(status().isOk())
        .andExpect(
            header()
                .string(
                    "ETag",
                    org.hamcrest.Matchers.not(createResult.getResponse().getHeader("ETag"))))
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(result.getResponse().getHeader("ETag"))
                    .isEqualTo(
                        "\""
                            + repository.findByDraftId(created.getDraftId()).orElseThrow().getEtag()
                            + "\""));

    org.mockito.Mockito.verify(viewServiceSpy, org.mockito.Mockito.never())
        .retrieveByDraftIdWithEtag(org.mockito.ArgumentMatchers.anyString());
  }

  @Test
  void patchDoesNotReReadEtagThroughASeparateViewServiceCall() throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                                {
                                  "specKey": "d2b-patch-key",
                                  "name": "D2b Patch Spec"
                                }
                                """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("d2b-patch-key").stream()
            .findFirst()
            .orElseThrow();

    org.mockito.Mockito.clearInvocations(viewServiceSpy);

    mockMvc
        .perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(
                    "/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType("application/merge-patch+json")
                .content(
                    """
                                {
                                  "description": "D2b patch changed"
                                }
                                """))
        .andExpect(status().isOk())
        .andExpect(
            header()
                .string(
                    "ETag",
                    org.hamcrest.Matchers.not(createResult.getResponse().getHeader("ETag"))))
        .andExpect(
            result ->
                org.assertj.core.api.Assertions.assertThat(result.getResponse().getHeader("ETag"))
                    .isEqualTo(
                        "\""
                            + repository.findByDraftId(created.getDraftId()).orElseThrow().getEtag()
                            + "\""));

    org.mockito.Mockito.verify(viewServiceSpy, org.mockito.Mockito.never())
        .retrieveByDraftIdWithEtag(org.mockito.ArgumentMatchers.anyString());
  }

  // B4: retrieveById/retrieveByDraftId's cache-miss suppliers must build the cached body+ETag
  // pair from a single repository lookup, not two separate, independently racing viewService
  // calls (one for the body, one for the ETag) — otherwise an activation or retirement that
  // commits between those two calls pairs this response's body with a different transaction's
  // ETag, and that mismatched pair gets written into the cache and served for up to 300 seconds
  // (the single-resource TTL), not just returned once.
  @Test
  void getByIdOnCacheMissDoesNotMakeASeparateEtagLookup() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-b4-get-001",
            "b4-get-key",
            "draft-b4-get-001",
            "1.0",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-b4-get-001",
            "draft-b4-get-001",
            "{\"name\":\"B4 Get Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("b4-get-key"),
            BigInteger.ONE));

    org.mockito.Mockito.clearInvocations(viewServiceSpy);

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/ispec-b4-get-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk());

    org.mockito.Mockito.verify(viewServiceSpy, org.mockito.Mockito.never())
        .etagForId(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void getByIdWithVersionOnCacheMissDoesNotMakeASeparateEtagLookup() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-b4-get-version-001",
            "b4-get-version-key",
            "draft-b4-get-version-001",
            "1",
            SpecificationLifecycleStatus.RETIRED,
            "ispec-b4-get-version-001",
            "draft-b4-get-version-001",
            "{\"name\":\"B4 Get Version Spec\"}",
            java.time.Instant.parse("2026-07-11T00:00:00Z"),
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            NaasFixtures.naasIdFor("b4-get-version-key"),
            BigInteger.ONE));

    org.mockito.Mockito.clearInvocations(viewServiceSpy);

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/ispec-b4-get-version-001")
                .with(user("tester").roles("DEVOPS"))
                .param("version", "1"))
        .andExpect(status().isOk());

    org.mockito.Mockito.verify(viewServiceSpy, org.mockito.Mockito.never())
        .etagForId(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void getByDraftIdOnCacheMissDoesNotMakeASeparateEtagLookup() throws Exception {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-b4-get-draft-001",
            "b4-get-draft-key",
            "draft-b4-get-draft-001",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            "ispec-b4-get-draft-001",
            "draft-b4-get-draft-001",
            "{\"name\":\"B4 Get Draft Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("b4-get-draft-key"),
            BigInteger.ONE));

    org.mockito.Mockito.clearInvocations(viewServiceSpy);

    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification/draft/draft-b4-get-draft-001")
                .with(user("tester").roles("DEVOPS")))
        .andExpect(status().isOk())
        .andExpect(header().string("ETag", "\"draft-b4-get-draft-001\""));

    org.mockito.Mockito.verify(viewServiceSpy, org.mockito.Mockito.never())
        .retrieveByDraftId(
            org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
  }

  // C1: framework-error mapping (id_ms_specification.md #4.1) — HttpMediaTypeNotSupported /
  // HttpRequestMethodNotSupported / HttpMediaTypeNotAcceptable / NoResourceFoundException
  // currently fall through GlobalExceptionHandler's catch-all to a generic 500 INTERNAL_ERROR
  // instead of the governed 415/405/406/404 contracts below.

  @Test
  void patchDraftWithJsonContentTypeInsteadOfMergePatchReturns415UnsupportedMediaTypeContract()
      throws Exception {
    var createResult =
        mockMvc
            .perform(
                post("/intentManagement/v5/intentSpecification")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType("application/json")
                    .content(
                        NaasFixtures.completeCreate(
                            jdbc,
                            """
                        {
                          "specKey": "c1-415-content-type-key",
                          "name": "C1 415 Content Type Spec"
                        }
                        """)))
            .andExpect(status().isCreated())
            .andReturn();

    IntentSpecificationRecord created =
        repository.findBySpecKeyOrderByCreatedAtAsc("c1-415-content-type-key").stream()
            .findFirst()
            .orElseThrow();

    mockMvc
        .perform(
            patch("/intentManagement/v5/intentSpecification/draft/" + created.getDraftId())
                .with(user("tester").roles("DEVOPS"))
                .header("If-Match", createResult.getResponse().getHeader("ETag"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"description\":\"wrong content type\"}"))
        .andExpect(status().isUnsupportedMediaType())
        .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"))
        .andExpect(jsonPath("$.reason").value("UNSUPPORTED_MEDIA_TYPE"));
  }

  @Test
  void putOnActiveSpecificationRouteReturns405MethodNotAllowedContract() throws Exception {
    String allowHeader =
        mockMvc
            .perform(
                put("/intentManagement/v5/intentSpecification/ispec-c1-405-route")
                    .with(user("tester").roles("DEVOPS"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}"))
            .andExpect(status().isMethodNotAllowed())
            .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
            .andExpect(jsonPath("$.reason").value("METHOD_NOT_ALLOWED"))
            .andExpect(header().string("X-Platform-Extension", "true"))
            .andExpect(header().exists("Allow"))
            .andReturn()
            .getResponse()
            .getHeader("Allow");

    assertThat(allowHeader.split("\\s*,\\s*")).containsExactlyInAnyOrder("DELETE", "GET");
  }

  @Test
  void listSpecificationsWithUnacceptableMediaTypeReturns406NotAcceptableContract()
      throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/intentSpecification")
                .with(user("tester").roles("DEVOPS"))
                .accept(MediaType.APPLICATION_XML))
        .andExpect(status().isNotAcceptable())
        .andExpect(jsonPath("$.code").value("NOT_ACCEPTABLE"))
        .andExpect(jsonPath("$.reason").value("NOT_ACCEPTABLE"));
  }

  @Test
  void unknownRouteReturns404WithRouteNotFoundReasonContract() throws Exception {
    mockMvc
        .perform(
            get("/intentManagement/v5/totally-unknown-path").with(user("tester").roles("DEVOPS")))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
        .andExpect(jsonPath("$.reason").value("ROUTE_NOT_FOUND"))
        .andExpect(header().string("X-Platform-Extension", "true"));
  }

  @Test
  void unknownRouteReasonIsDistinctFromMissingSpecificationReason() throws Exception {
    var routeResult =
        mockMvc
            .perform(
                get("/intentManagement/v5/totally-unknown-path")
                    .with(user("tester").roles("DEVOPS")))
            .andReturn();

    var specResult =
        mockMvc
            .perform(
                get("/intentManagement/v5/intentSpecification/ispec-c1-404-does-not-exist")
                    .with(user("tester").roles("DEVOPS")))
            .andExpect(status().isNotFound())
            .andReturn();

    assertThat(routeResult.getResponse().getContentAsString())
        .contains("\"reason\":\"ROUTE_NOT_FOUND\"");
    assertThat(specResult.getResponse().getContentAsString())
        .contains("\"reason\":\"INTENT_SPECIFICATION_NOT_FOUND\"");
  }
}
