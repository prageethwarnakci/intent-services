package com.intentplatform.intentcontrollerms.functional.support;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Shared WireMock wiring for the functional suite, extended by every functional test class so IC
 * MS's one outbound dependency (ID MS) stays stubbed rather than requiring a real ID MS instance --
 * keeps this a single-service functional suite, matching {@code
 * IdMsSpecificationLookupClientTest}'s existing pattern. Most routes never call ID MS at all (only
 * {@code submit: true} admission does); subclasses that need a stub can prime {@link #WIRE_MOCK}
 * directly.
 *
 * <p>{@link AutoConfigureTestRestTemplate} is required here under Boot 4.1.1: unlike 3.5.x, a
 * {@code RANDOM_PORT} {@code @SpringBootTest} no longer auto-registers a {@code TestRestTemplate}
 * bean, so every subclass that autowires one (all four functional test classes) needs this
 * annotation applied somewhere in its type hierarchy.
 */
@AutoConfigureTestRestTemplate
public abstract class FunctionalWireMockSupport {

  @RegisterExtension
  protected static final WireMockExtension WIRE_MOCK =
      WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

  @DynamicPropertySource
  static void idMsBaseUrl(DynamicPropertyRegistry registry) {
    registry.add("intent.id-ms.base-url", WIRE_MOCK::baseUrl);
  }
}
