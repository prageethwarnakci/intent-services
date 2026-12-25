package com.intentplatform.intentcontrollerms.client;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@Component
public class IdMsSpecificationLookupClient {

  static final String INSTANCE_NAME = "ic-ms-id-ms-lookup";
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
  private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

  private final RestClient restClient;
  private final CircuitBreaker circuitBreaker;
  private final Retry retry;
  private final ActiveSpecificationCache cache;
  private final IdMsServiceTokenProvider serviceTokenProvider;

  public IdMsSpecificationLookupClient(
      RestClient.Builder restClientBuilder,
      IdMsClientProperties properties,
      CircuitBreakerRegistry circuitBreakerRegistry,
      RetryRegistry retryRegistry,
      ActiveSpecificationCache cache,
      IdMsServiceTokenProvider serviceTokenProvider) {
    this.restClient =
        restClientBuilder
            .baseUrl(properties.baseUrl())
            .requestFactory(clientHttpRequestFactory())
            .build();
    this.circuitBreaker = circuitBreakerRegistry.circuitBreaker(INSTANCE_NAME);
    this.retry = retryRegistry.retry(INSTANCE_NAME);
    this.cache = cache;
    this.serviceTokenProvider = serviceTokenProvider;
  }

  private static ClientHttpRequestFactory clientHttpRequestFactory() {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout((int) CONNECT_TIMEOUT.toMillis());
    factory.setReadTimeout((int) READ_TIMEOUT.toMillis());
    return factory;
  }

  public ActiveSpecificationLookupResult lookupActiveSpecification(String intentSpecificationId) {
    Supplier<ActiveSpecificationLookupResult> decorated =
        Retry.decorateSupplier(
            retry,
            CircuitBreaker.decorateSupplier(circuitBreaker, () -> fetch(intentSpecificationId)));

    try {
      ActiveSpecificationLookupResult result = decorated.get();
      cache.put(intentSpecificationId, result);
      return result;
    } catch (IdMsLookupRemoteFailureException | CallNotPermittedException remoteFailure) {
      return cache
          .getFresh(intentSpecificationId)
          .orElseThrow(
              () ->
                  new IdMsSpecificationLookupUnavailableException(
                      "Intent creation or update cannot be accepted because the applicable ACTIVE"
                          + " IntentSpecification could not be confirmed.",
                      remoteFailure));
    }
  }

  private ActiveSpecificationLookupResult fetch(String intentSpecificationId) {
    try {
      JsonNode body =
          restClient
              .get()
              .uri(
                  "/intentManagement/v5/intentSpecification/{id}?fields=id,version,lifecycleStatus,expressionSpecification",
                  intentSpecificationId)
              .header("Authorization", "Bearer " + serviceTokenProvider.currentToken())
              // ID MS caches specification reads; an admission decision needs its source of truth
              // (ADR-019), on every attempt including retries.
              .header("Cache-Control", "no-cache")
              .retrieve()
              .body(JsonNode.class);
      return toResult(body);
    } catch (HttpClientErrorException.NotFound notFound) {
      throw new IdMsSpecificationNotFoundException(
          "IntentSpecification " + intentSpecificationId + " was not found.");
    } catch (HttpClientErrorException.TooManyRequests tooManyRequests) {
      throw new IdMsLookupRemoteFailureException(
          "ID MS returned 429 Too Many Requests.", tooManyRequests);
    } catch (HttpClientErrorException
        | HttpServerErrorException
        | ResourceAccessException remoteFailure) {
      // Any other 4xx (e.g. 401/403 from a misconfigured or rotated service-JWT secret) is
      // treated the same as a 5xx or connection failure: IC MS cannot confirm the active
      // specification, so this degrades to the circuit-breaker/cache-fallback path rather than
      // an unmapped 500.
      throw new IdMsLookupRemoteFailureException(
          "ID MS lookup failed: " + remoteFailure.getMessage(), remoteFailure);
    }
  }

  private ActiveSpecificationLookupResult toResult(JsonNode body) {
    String id = body.path("id").asText();
    String version = body.path("version").asText(null);
    String lifecycleStatus = body.path("lifecycleStatus").asText(null);
    if ("ACTIVE".equalsIgnoreCase(lifecycleStatus) && (version == null || version.isBlank())) {
      // An ACTIVE specification without a version cannot supply the version IC MS carries in
      // IntentValidatedEvent; fail closed rather than cache or admit an incomplete result.
      throw new IdMsSpecificationLookupUnavailableException(
          "Intent creation or update cannot be accepted because the ACTIVE IntentSpecification"
              + " returned by ID MS has no version.",
          null);
    }
    String expressionSpecificationIri =
        body.path("expressionSpecification").path("iri").asText(null);
    return new ActiveSpecificationLookupResult(
        id, version, lifecycleStatus, expressionSpecificationIri);
  }
}
