package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentdefinitionms.error.ServiceException;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The {@code lifecycleStatus} filter of the list does not depend on the default locale (OpenSpec
 * change {@code id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652, locale
 * audit). Over HTTP the controller upper-cases the filter with {@code Locale.ROOT} before it calls
 * the view service, so the service's own conversion never sees a lower-case value on the wire; the
 * service is also public, and under a Turkish default locale {@code "active".toUpperCase()} would
 * be {@code ACTIVE} with a dotted capital I, which no status is. The service is called directly
 * with the lower-case value.
 *
 * <p>The default locale is JVM-wide: it is set in {@link #useTurkish()} and restored in {@link
 * #restoreLocale()}, which runs after each test whatever its result.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-view-locale;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSpecificationViewServiceTurkishLocaleTest {

  @Autowired private IntentSpecificationRecordRepository repository;

  @Autowired private IntentSpecificationViewService viewService;

  private Locale originalLocale;

  @BeforeEach
  void useTurkish() {
    originalLocale = Locale.getDefault();
    Locale.setDefault(Locale.forLanguageTag("tr-TR"));
    repository.deleteAll();
    save("ispec-locale-draft", SpecificationLifecycleStatus.DRAFT);
    save("ispec-locale-active", SpecificationLifecycleStatus.ACTIVE);
    save("ispec-locale-retired", SpecificationLifecycleStatus.RETIRED);
  }

  @AfterEach
  void restoreLocale() {
    Locale.setDefault(originalLocale);
  }

  private void save(String id, SpecificationLifecycleStatus status) {
    repository.save(
        new IntentSpecificationRecord(
            id,
            id + "-key",
            id + "-draft",
            NaasFixtures.orFreshVersion(status == SpecificationLifecycleStatus.DRAFT ? null : "1"),
            status,
            id,
            id + "-draft",
            "{\"name\":\"Locale Spec\"}",
            Instant.parse("2026-07-12T00:00:00Z"),
            null,
            NaasFixtures.naasIdFor(id + "-key"),
            BigInteger.ONE));
  }

  private List<String> idsFor(String lifecycleStatus) {
    return viewService
        .listSpecifications(0, 20, lifecycleStatus, null, null, null)
        .getContent()
        .stream()
        .map((ObjectNode node) -> node.get("id").asText())
        .toList();
  }

  @Test
  @DisplayName("Locale: the control, the default locale is Turkish for the test")
  void theDefaultLocaleIsTurkish() {
    assertThat("TITLE".toLowerCase()).isEqualTo("t\u0131tle");
    assertThat("active".toUpperCase()).isEqualTo("ACT\u0130VE");
  }

  @Test
  @DisplayName("Locale: a lower-case status with an i filters as under English")
  void aLowerCaseStatusWithAnIFiltersAsUnderEnglish() {
    assertThat(idsFor("active")).containsExactly("ispec-locale-active");
    assertThat(idsFor("retired")).containsExactly("ispec-locale-retired");
    assertThat(idsFor("Active")).containsExactly("ispec-locale-active");
    assertThat(idsFor("draft")).containsExactly("ispec-locale-draft");
  }

  @Test
  @DisplayName("Locale: a value that is not a status is still refused")
  void aValueThatIsNotAStatusIsStillRefused() {
    assertThatThrownBy(() -> idsFor("inactive")).isInstanceOf(ServiceException.class);
    assertThatThrownBy(() -> idsFor("bogus")).isInstanceOf(ServiceException.class);
  }
}
