package com.intentplatform.intentcontrollerms.client;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Uses a small sliding window and a single retry attempt (overriding the governed production
 * defaults in application.yml) so the circuit trips deterministically within a handful of calls
 * instead of the real 20-call/10-minimum-call window.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccircuitbreaker;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "resilience4j.circuitbreaker.instances.ic-ms-id-ms-lookup.sliding-window-size=4",
      "resilience4j.circuitbreaker.instances.ic-ms-id-ms-lookup.minimum-number-of-calls=4",
      "resilience4j.circuitbreaker.instances.ic-ms-id-ms-lookup.wait-duration-in-open-state=30s",
      "resilience4j.retry.instances.ic-ms-id-ms-lookup.max-attempts=1"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IdMsCircuitBreakerOpensTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @DynamicPropertySource
  static void idMsBaseUrl(DynamicPropertyRegistry registry) {
    registry.add("intent.id-ms.base-url", wireMock::baseUrl);
  }

  @Autowired private IdMsSpecificationLookupClient client;
  @Autowired private CircuitBreakerRegistry circuitBreakerRegistry;

  @Test
  void circuitOpensAfterRepeatedRemoteFailuresAndShortCircuitsFurtherCalls() {
    wireMock.stubFor(
        get(urlPathEqualTo("/intentManagement/v5/intentSpecification/ispec-flaky-001"))
            .willReturn(aResponse().withStatus(503)));

    for (int i = 0; i < 6; i++) {
      try {
        client.lookupActiveSpecification("ispec-flaky-001");
      } catch (RuntimeException expected) {
        // Every call fails while the simulated ID MS dependency is down; the assertions below
        // confirm the circuit actually opened rather than just repeatedly hitting the wire.
      }
    }

    CircuitBreaker circuitBreaker =
        circuitBreakerRegistry.circuitBreaker(IdMsSpecificationLookupClient.INSTANCE_NAME);
    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(wireMock.getAllServeEvents().size()).isLessThan(6);
  }
}
