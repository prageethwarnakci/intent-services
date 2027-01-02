package com.intentplatform.intentcontrollerms.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icidmsclient;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.id-ms.active-specification-cache-ttl=5m"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IdMsSpecificationLookupClientTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @DynamicPropertySource
  static void idMsBaseUrl(DynamicPropertyRegistry registry) {
    registry.add("intent.id-ms.base-url", wireMock::baseUrl);
  }

  @Autowired private IdMsSpecificationLookupClient client;
  @Autowired private CircuitBreakerRegistry circuitBreakerRegistry;

  @BeforeEach
  void resetCircuitBreaker() {
    circuitBreakerRegistry.circuitBreaker(IdMsSpecificationLookupClient.INSTANCE_NAME).reset();
  }

  @Test
  void lookupReturnsActiveSpecificationOnSuccess() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-hss-001"))
            .willReturn(
                okJson(
                    "{\"id\":\"ispec-hss-001\",\"version\":\"1.20\",\"lifecycleStatus\":\"ACTIVE\","
                        + "\"expressionSpecification\":{\"iri\":\"https://ime.example.com.au/tio/hospital-surgical-slice/v1.0\"}}")));

    ActiveSpecificationLookupResult result = client.lookupActiveSpecification("ispec-hss-001");

    assertThat(result.id()).isEqualTo("ispec-hss-001");
    assertThat(result.version()).isEqualTo("1.20");
    assertThat(result.isActive()).isTrue();
    assertThat(result.expressionSpecificationIri())
        .isEqualTo("https://ime.example.com.au/tio/hospital-surgical-slice/v1.0");

    wireMock.verify(
        getRequestedFor(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-hss-001"))
            .withHeader("Authorization", matching("Bearer .+")));
  }

  @Test
  void lookupTreatsAnUnexpectedClientErrorAsRemoteFailureNotAnUnmappedException() {
    // e.g. 401/403 from a rotated or misconfigured service-JWT secret; must degrade the same way
    // as a 5xx or connection failure, not propagate as an unhandled exception.
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-unauthorized-001"))
            .willReturn(aResponse().withStatus(401)));

    assertThatThrownBy(() -> client.lookupActiveSpecification("ispec-unauthorized-001"))
        .isInstanceOf(IdMsSpecificationLookupUnavailableException.class);
  }

  /**
   * CR-002 / D5: an ACTIVE response with no usable version cannot establish the version IC MS must
   * carry in IntentValidatedEvent, so it fails closed through the lookup-unavailable path.
   */
  @Test
  void lookupFailsClosedWhenActiveResponseHasNoVersion() {
    stubSpecificationBody(
        "ispec-noversion-001", "{\"id\":\"ispec-noversion-001\",\"lifecycleStatus\":\"ACTIVE\"}");

    assertThatThrownBy(() -> client.lookupActiveSpecification("ispec-noversion-001"))
        .isInstanceOf(IdMsSpecificationLookupUnavailableException.class);
  }

  @Test
  void lookupFailsClosedWhenActiveResponseHasNullVersion() {
    stubSpecificationBody(
        "ispec-nullversion-001",
        "{\"id\":\"ispec-nullversion-001\",\"version\":null,\"lifecycleStatus\":\"ACTIVE\"}");

    assertThatThrownBy(() -> client.lookupActiveSpecification("ispec-nullversion-001"))
        .isInstanceOf(IdMsSpecificationLookupUnavailableException.class);
  }

  @Test
  void lookupFailsClosedWhenActiveResponseHasBlankVersion() {
    stubSpecificationBody(
        "ispec-blankversion-001",
        "{\"id\":\"ispec-blankversion-001\",\"version\":\"  \",\"lifecycleStatus\":\"ACTIVE\"}");

    assertThatThrownBy(() -> client.lookupActiveSpecification("ispec-blankversion-001"))
        .isInstanceOf(IdMsSpecificationLookupUnavailableException.class);
  }

  private static void stubSpecificationBody(String id, String body) {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/" + id))
            .willReturn(okJson(body)));
  }

  @Test
  void lookupThrowsNotFoundForMissingSpecificationAndDoesNotFallBackToCache() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-missing"))
            .willReturn(aResponse().withStatus(404)));

    assertThatThrownBy(() -> client.lookupActiveSpecification("ispec-missing"))
        .isInstanceOf(IdMsSpecificationNotFoundException.class);
  }

  @Test
  void lookupRetriesTransientFailureAndSucceeds() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-retry-001"))
            .inScenario("retry-then-success")
            .whenScenarioStateIs(STARTED)
            .willReturn(aResponse().withStatus(503))
            .willSetStateTo("second-attempt"));
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-retry-001"))
            .inScenario("retry-then-success")
            .whenScenarioStateIs("second-attempt")
            .willReturn(
                okJson(
                    "{\"id\":\"ispec-retry-001\",\"version\":\"1.0\",\"lifecycleStatus\":\"ACTIVE\"}")));

    ActiveSpecificationLookupResult result = client.lookupActiveSpecification("ispec-retry-001");

    assertThat(result.isActive()).isTrue();
    assertThat(result.version()).isEqualTo("1.0");
  }

  @Test
  void lookupFailsClosedWhenRemoteUnavailableAndNoCacheExists() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-unavailable-001"))
            .willReturn(aResponse().withStatus(503)));

    assertThatThrownBy(() -> client.lookupActiveSpecification("ispec-unavailable-001"))
        .isInstanceOf(IdMsSpecificationLookupUnavailableException.class);
  }

  @Test
  void lookupFallsBackToCacheWhenRemoteUnavailableAfterAPriorSuccess() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-cached-001"))
            .inScenario("cache-fallback")
            .whenScenarioStateIs(STARTED)
            .willReturn(
                okJson(
                    "{\"id\":\"ispec-cached-001\",\"version\":\"2.0\",\"lifecycleStatus\":\"ACTIVE\"}"))
            .willSetStateTo("now-unavailable"));
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-cached-001"))
            .inScenario("cache-fallback")
            .whenScenarioStateIs("now-unavailable")
            .willReturn(aResponse().withStatus(503)));

    ActiveSpecificationLookupResult first = client.lookupActiveSpecification("ispec-cached-001");
    assertThat(first.version()).isEqualTo("2.0");

    ActiveSpecificationLookupResult second = client.lookupActiveSpecification("ispec-cached-001");

    assertThat(second).isEqualTo(first);
  }

  @Test
  void lookupSendsCacheControlNoCacheSoIdMsAnswersFromItsSource() {
    // OpenSpec cache-refresh-at-lifecycle 2.2 (RED): ID MS caches specification reads, so an
    // admission decision must ask for the source of truth (ADR-019: the lookup sends no-cache).
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-nocache-001"))
            .willReturn(
                okJson(
                    "{\"id\":\"ispec-nocache-001\",\"version\":\"1.0\",\"lifecycleStatus\":\"ACTIVE\"}")));

    client.lookupActiveSpecification("ispec-nocache-001");

    wireMock.verify(
        getRequestedFor(
                urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-nocache-001"))
            .withHeader("Cache-Control", equalTo("no-cache")));
  }

  @Test
  void everyRetryAttemptSendsCacheControlNoCache() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-nocache-retry"))
            .inScenario("nocache-retry")
            .whenScenarioStateIs(STARTED)
            .willReturn(aResponse().withStatus(503))
            .willSetStateTo("second-attempt"));
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-nocache-retry"))
            .inScenario("nocache-retry")
            .whenScenarioStateIs("second-attempt")
            .willReturn(
                okJson(
                    "{\"id\":\"ispec-nocache-retry\",\"version\":\"1.0\",\"lifecycleStatus\":\"ACTIVE\"}")));

    client.lookupActiveSpecification("ispec-nocache-retry");

    wireMock.verify(
        2,
        getRequestedFor(
                urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-nocache-retry"))
            .withHeader("Cache-Control", equalTo("no-cache")));
  }
}
