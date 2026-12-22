package com.intentplatform.intentcontrollerms.persistence;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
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

/**
 * Uses a small sliding window (overriding the governed production defaults in application.yml) so
 * the circuit trips deterministically within a handful of calls instead of the real
 * 20-call/10-minimum-call window. Mirrors {@code IdMsCircuitBreakerOpensTest} for the platform's
 * other synchronous remote dependency (Task 10 / PR #31 review finding 10: ic-ms had a circuit
 * breaker for the ID MS lookup call but none for webhook callback delivery).
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icwebhookcircuitbreaker;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.hub.allow-http-callbacks=true",
      "intent.hub.allow-private-network-callbacks=true",
      "resilience4j.circuitbreaker.instances.ic-ms-webhook-callback.sliding-window-size=4",
      "resilience4j.circuitbreaker.instances.ic-ms-webhook-callback.minimum-number-of-calls=4",
      "resilience4j.circuitbreaker.instances.ic-ms-webhook-callback.wait-duration-in-open-state=30s"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookCircuitBreakerOpensTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @Autowired private JdkWebhookDeliverySender sender;
  @Autowired private CircuitBreakerRegistry circuitBreakerRegistry;

  @Test
  void circuitOpensAfterRepeatedRemoteFailuresAndShortCircuitsFurtherCalls() {
    wireMock.stubFor(
        post(urlPathEqualTo("/listener/flaky")).willReturn(aResponse().withStatus(503)));
    String callbackUrl = wireMock.baseUrl() + "/listener/flaky";

    for (int i = 0; i < 6; i++) {
      try {
        sender.send(callbackUrl, "{}");
      } catch (RuntimeException expected) {
        // Every call fails while the simulated subscriber endpoint is down; the assertions below
        // confirm the circuit actually opened rather than just repeatedly hitting the wire.
      }
    }

    CircuitBreaker circuitBreaker =
        circuitBreakerRegistry.circuitBreaker(JdkWebhookDeliverySender.CIRCUIT_BREAKER_NAME);
    assertThat(circuitBreaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    assertThat(wireMock.getAllServeEvents().size()).isLessThan(6);
  }
}
