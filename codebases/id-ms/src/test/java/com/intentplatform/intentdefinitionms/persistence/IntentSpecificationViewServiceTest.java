package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-view;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSpecificationViewServiceTest {

  @Autowired private IntentSpecificationRecordRepository repository;

  @Autowired private IntentSpecificationViewService viewService;

  @Test
  void retrieveActiveByIdReturnsCurrentActiveVersion() {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-active-001",
            "shared-spec-key",
            "draft-active-001",
            "1.19",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-active-001",
            "draft-active-001",
            "{\"name\":\"Active Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("shared-spec-key"),
            BigInteger.ONE));

    var response = viewService.retrieveById("ispec-active-001", null);

    assertThat(response.get("id").asText()).isEqualTo("ispec-active-001");
    assertThat(response.get("lifecycleStatus").asText()).isEqualTo("ACTIVE");
    assertThat(response.get("version").asText()).isEqualTo("1.19");
    assertThat(response.get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/ispec-active-001?version=1.19");
    // Non-regression: ACTIVE records must keep using activatedAt for statusChangeDate.
    assertThat(response.get("statusChangeDate").asText()).isEqualTo("2026-07-12T00:00:00Z");
  }

  @Test
  void retrieveByIdWithVersionReturnsHistoricalVersionWhenRequested() {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-shared-001",
            "shared-spec-key",
            "draft-shared-001",
            "1",
            SpecificationLifecycleStatus.RETIRED,
            "ispec-shared-001",
            "draft-shared-001",
            "{\"name\":\"Historical Spec\"}",
            java.time.Instant.parse("2026-07-11T00:00:00Z"),
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            NaasFixtures.naasIdFor("shared-spec-key"),
            BigInteger.ONE));
    repository.save(
        new IntentSpecificationRecord(
            "ispec-shared-001",
            "shared-spec-key",
            "draft-shared-002",
            "2",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-shared-001",
            "draft-shared-002",
            "{\"name\":\"Active Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("shared-spec-key"),
            BigInteger.ONE));

    var response = viewService.retrieveById("ispec-shared-001", "1");

    assertThat(response.get("id").asText()).isEqualTo("ispec-shared-001");
    assertThat(response.get("version").asText()).isEqualTo("1");
    assertThat(response.get("lifecycleStatus").asText()).isEqualTo("RETIRED");
    assertThat(response.get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/ispec-shared-001?version=1");
    // B6: for a RETIRED record, statusChangeDate must be retiredAt, not activatedAt.
    assertThat(response.get("statusChangeDate").asText()).isEqualTo("2026-07-12T00:00:00Z");
  }

  @Test
  void retrieveByDraftIdReturnsDraftCandidateWhenStillMutable() {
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

    var response = viewService.retrieveByDraftId("draft-001");

    assertThat(response.get("id").asText()).isEqualTo("ispec-draft-001");
    assertThat(response.get("lifecycleStatus").asText()).isEqualTo("DRAFT");
    assertThat(response.get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/draft/draft-001");
    assertThat(response.get("_links").get("activate").get("method").asText()).isEqualTo("PATCH");
    assertThat(response.get("_links").has("provenance")).isFalse();
  }

  @Test
  void retrieveByDraftIdReturnsOfficialVersionAfterActivation() {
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

    var response = viewService.retrieveByDraftId("draft-002");

    assertThat(response.get("id").asText()).isEqualTo("ispec-draft-002");
    assertThat(response.get("draftId").asText()).isEqualTo("draft-002");
    assertThat(response.get("version").asText()).isEqualTo("2");
    assertThat(response.get("lifecycleStatus").asText()).isEqualTo("ACTIVE");
    assertThat(response.get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/ispec-draft-002?version=2");
    assertThat(response.get("_links").get("self").get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/ispec-draft-002?version=2");
    assertThat(response.get("_links").get("self").get("method").asText()).isEqualTo("GET");
    assertThat(response.get("_links").get("provenance").get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification/draft/draft-002");
    assertThat(response.get("_links").get("collection").get("href").asText())
        .isEqualTo("/intentManagement/v5/intentSpecification");
    assertThat(response.get("_links").has("official")).isFalse();
    assertThat(response.get("_links").has("patch")).isFalse();
    assertThat(response.get("_links").has("replace")).isFalse();
    assertThat(response.get("_links").has("delete")).isFalse();
    assertThat(response.get("_links").has("activate")).isFalse();
  }

  @Test
  void retrieveByDraftIdThrowsWhenDraftDoesNotExist() {
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> viewService.retrieveByDraftId("missing-draft"))
        .isInstanceOf(com.intentplatform.intentdefinitionms.error.ResourceNotFoundException.class)
        .hasMessageContaining("Specification not found: missing-draft");
  }

  // B4: the combined lookup must derive the body and the ETag from the exact same repository
  // read, not two separate queries, so an activation/retirement racing between them can no
  // longer pair this response's body with a different transaction's ETag.
  @Test
  void retrieveByIdWithEtagReturnsBodyAndEtagFromTheSameLookup() {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-b4-combined-001",
            "b4-combined-key",
            "draft-b4-combined-001",
            "1.0",
            SpecificationLifecycleStatus.ACTIVE,
            "ispec-b4-combined-001",
            "combined-etag-001",
            "{\"name\":\"B4 Combined Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("b4-combined-key"),
            BigInteger.ONE));

    IntentSpecificationReadCache.CachedObject cached =
        viewService.retrieveByIdWithEtag("ispec-b4-combined-001", null);

    assertThat(cached.body().get("id").asText()).isEqualTo("ispec-b4-combined-001");
    assertThat(cached.etag()).isEqualTo("combined-etag-001");
  }

  @Test
  void retrieveByDraftIdWithEtagReturnsBodyAndEtagFromTheSameLookup() {
    repository.save(
        new IntentSpecificationRecord(
            "ispec-b4-combined-draft-001",
            "b4-combined-draft-key",
            "draft-b4-combined-draft-001",
            NaasFixtures.orFreshVersion(null),
            SpecificationLifecycleStatus.DRAFT,
            "ispec-b4-combined-draft-001",
            "combined-draft-etag-001",
            "{\"name\":\"B4 Combined Draft Spec\"}",
            java.time.Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor("b4-combined-draft-key"),
            BigInteger.ONE));

    IntentSpecificationReadCache.CachedObject cached =
        viewService.retrieveByDraftIdWithEtag("draft-b4-combined-draft-001");

    assertThat(cached.body().get("draftId").asText()).isEqualTo("draft-b4-combined-draft-001");
    assertThat(cached.etag()).isEqualTo("combined-draft-etag-001");
  }

  // ID-AC-017: the page total is the total matching records, not the size of a partial window.
  @Test
  void listSpecificationsPartialWindowReportsTheTrueTotal_IdAc017() {
    repository.deleteAll();
    for (int i = 1; i <= 3; i++) {
      repository.save(
          new IntentSpecificationRecord(
              "ispec-vs-window-00" + i,
              "vs-window-key-" + i,
              "draft-vs-window-00" + i,
              NaasFixtures.orFreshVersion(null),
              SpecificationLifecycleStatus.DRAFT,
              "ispec-vs-window-00" + i,
              "draft-vs-window-00" + i,
              "{\"name\":\"VS Window " + i + "\"}",
              java.time.Instant.parse("2026-07-12T00:00:00Z").plusSeconds(i),
              null,
              NaasFixtures.naasIdFor("vs-window-key-" + i),
              BigInteger.ONE));
    }
    long total = repository.count();

    var page = viewService.listSpecifications(1, 5, null, null, null, null);

    assertThat(page.getContent()).hasSize((int) total - 1);
    assertThat(page.getTotalElements()).isEqualTo(total);
  }
}
