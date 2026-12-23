package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.error.PreconditionFailedException;
import com.intentplatform.intentcontrollerms.error.PreconditionRequiredException;
import com.intentplatform.intentcontrollerms.error.ResourceNotFoundException;
import com.intentplatform.intentcontrollerms.error.ServiceException;
import com.intentplatform.intentcontrollerms.persistence.HubSubscriptionService.HubCaller;
import com.intentplatform.intentcontrollerms.persistence.HubSubscriptionService.SubscriptionResult;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:ichubsubscriptionservice;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HubSubscriptionServiceTest {

  private static final String OWNER = "service-test-owner";
  private static final HubCaller OWNER_CALLER = new HubCaller(OWNER, false);

  @Autowired private HubSubscriptionService service;
  @Autowired private EventSubscriptionRecordRepository repository;
  @Autowired private ObjectMapper objectMapper;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  // Fixture callbacks below use https://ime.example.com/..., which CallbackUrlValidator's
  // fail-closed DNS guard would otherwise need to resolve for real. Stub only that fixture
  // hostname to a safe public-looking address and delegate every other hostname (e.g. the
  // private-network negative-path fixture) to the platform resolver, so the validation logic
  // still runs rather than being bypassed.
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

  private ObjectNode createRequest(String callback, String query) {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("callback", callback);
    if (query != null) {
      request.put("query", query);
    }
    request.put("@type", "EventSubscription");
    return request;
  }

  @Test
  void createStrictSubscriptionReturnsHubHrefAndPersistsRouteFamily() {
    SubscriptionResult result =
        service.createSubscription(
            createRequest(
                "https://ime.example.com/listener/intent/events",
                "eventType=IntentStatusChangeEvent"),
            EventSubscriptionRouteFamily.STRICT_HUB,
            OWNER);

    assertThat(result.body().path("id").asText()).isNotBlank();
    assertThat(result.body().path("_links").path("self").path("href").asText())
        .startsWith("/intentManagement/v5/hub/");
    assertThat(result.etag()).isNotBlank();

    EventSubscriptionRecord saved =
        repository.findBySubscriptionId(result.body().path("id").asText()).orElseThrow();
    assertThat(saved.getRouteFamily()).isEqualTo(EventSubscriptionRouteFamily.STRICT_HUB);
    assertThat(saved.getCallbackUrl()).isEqualTo("https://ime.example.com/listener/intent/events");
  }

  @Test
  void createDomainSubscriptionReturnsIntentHubHref() {
    SubscriptionResult result =
        service.createSubscription(
            createRequest("https://ime.example.com/listener/intent/events", null),
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB,
            OWNER);

    assertThat(result.body().path("_links").path("self").path("href").asText())
        .startsWith("/intentManagement/v5/intent/hub/");
  }

  @Test
  void createSubscriptionRejectsAnOwnerMadeOnlyOfUnicodeWhiteSpace() {
    // U+00A0, U+0085 and U+2007 are White_Space but not Character.isWhitespace, so isBlank would
    // accept them as usable; only the White_Space definition rejects them (SEC-18).
    for (String owner : List.of("", " ", "\u00a0", "\u2007\u202f", "\u0085", "\u3000 \t")) {
      assertThatThrownBy(
              () ->
                  service.createSubscription(
                      createRequest("https://ime.example.com/listener/intent/events", null),
                      EventSubscriptionRouteFamily.STRICT_HUB,
                      owner))
          .as("owner %s", owner.codePoints().boxed().toList())
          .isInstanceOf(IllegalStateException.class);
    }
    assertThatThrownBy(
            () ->
                service.createSubscription(
                    createRequest("https://ime.example.com/listener/intent/events", null),
                    EventSubscriptionRouteFamily.STRICT_HUB,
                    null))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void createSubscriptionAcceptsAnOwnerWithAVisibleCharacterBesideWhiteSpace() {
    // A control or format character beside a visible character does not make the owner unusable;
    // a value made only of control or format characters is not usable (SEC-18).
    for (String owner : List.of(" a-b ", "\u00a0x", "\u001cy\u001f", "\u200bz")) {
      SubscriptionResult result =
          service.createSubscription(
              createRequest("https://ime.example.com/listener/intent/events", null),
              EventSubscriptionRouteFamily.STRICT_HUB,
              owner);
      assertThat(repository.findBySubscriptionId(result.body().path("id").asText()))
          .get()
          .extracting(EventSubscriptionRecord::getOwnerIdentity)
          .isEqualTo(owner);
    }
  }

  @Test
  void createSubscriptionRejectsAnOwnerMadeOnlyOfControlOrFormatCharacters() {
    for (String owner : List.of("\u001c", "​")) {
      assertThatThrownBy(
              () ->
                  service.createSubscription(
                      createRequest("https://ime.example.com/listener/intent/events", null),
                      EventSubscriptionRouteFamily.STRICT_HUB,
                      owner))
          .as("owner %s", owner.codePoints().boxed().toList())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Hub subscription owner is required");
    }
  }

  @Test
  void createSubscriptionRejectsMissingCallback() {
    ObjectNode request = objectMapper.createObjectNode().put("@type", "EventSubscription");

    assertThatThrownBy(
            () ->
                service.createSubscription(request, EventSubscriptionRouteFamily.STRICT_HUB, OWNER))
        .isInstanceOf(ServiceException.class);
  }

  @Test
  void createSubscriptionRejectsUnsupportedEventTypeFilter() {
    assertThatThrownBy(
            () ->
                service.createSubscription(
                    createRequest(
                        "https://ime.example.com/listener/intent/events",
                        "eventType=SomethingUnsupported"),
                    EventSubscriptionRouteFamily.STRICT_HUB,
                    OWNER))
        .isInstanceOf(ServiceException.class);
  }

  @Test
  void createSubscriptionRejectsHttpCallbackByDefault() {
    assertThatThrownBy(
            () ->
                service.createSubscription(
                    createRequest("http://consumer.example.com/listener/intent/events", null),
                    EventSubscriptionRouteFamily.STRICT_HUB,
                    OWNER))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("allowed subscriber HTTPS URL");
  }

  @Test
  void createSubscriptionRejectsPrivateNetworkCallback() {
    assertThatThrownBy(
            () ->
                service.createSubscription(
                    createRequest("https://localhost/listener/intent/events", null),
                    EventSubscriptionRouteFamily.STRICT_HUB,
                    OWNER))
        .isInstanceOf(ServiceException.class)
        .hasMessageContaining("allowed subscriber HTTPS URL");
  }

  @Test
  void retrieveSubscriptionReturnsPersistedRecord() {
    SubscriptionResult created =
        service.createSubscription(
            createRequest("https://ime.example.com/listener/intent/events", null),
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB,
            OWNER);
    String id = created.body().path("id").asText();

    SubscriptionResult retrieved = service.retrieveSubscription(id, OWNER_CALLER);

    assertThat(retrieved.body().path("id").asText()).isEqualTo(id);
    assertThat(retrieved.etag()).isEqualTo(created.etag());
  }

  @Test
  void retrieveSubscriptionForUnknownIdThrowsResourceNotFound() {
    assertThatThrownBy(() -> service.retrieveSubscription("sub-does-not-exist", OWNER_CALLER))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void deleteSubscriptionWithoutIfMatchThrowsPreconditionRequired() {
    SubscriptionResult created =
        service.createSubscription(
            createRequest("https://ime.example.com/listener/intent/events", null),
            EventSubscriptionRouteFamily.STRICT_HUB,
            OWNER);

    assertThatThrownBy(
            () ->
                service.deleteSubscription(created.body().path("id").asText(), null, OWNER_CALLER))
        .isInstanceOf(PreconditionRequiredException.class);
  }

  @Test
  void deleteSubscriptionWithMismatchedIfMatchThrowsPreconditionFailed() {
    SubscriptionResult created =
        service.createSubscription(
            createRequest("https://ime.example.com/listener/intent/events", null),
            EventSubscriptionRouteFamily.STRICT_HUB,
            OWNER);

    assertThatThrownBy(
            () ->
                service.deleteSubscription(
                    created.body().path("id").asText(),
                    "subscription-does-not-match-v1",
                    OWNER_CALLER))
        .isInstanceOf(PreconditionFailedException.class);
  }

  @Test
  void deleteSubscriptionSoftDeletesAndSubsequentRetrieveIs404() {
    SubscriptionResult created =
        service.createSubscription(
            createRequest("https://ime.example.com/listener/intent/events", null),
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB,
            OWNER);
    String id = created.body().path("id").asText();

    service.deleteSubscription(id, created.etag(), OWNER_CALLER);

    assertThatThrownBy(() -> service.retrieveSubscription(id, OWNER_CALLER))
        .isInstanceOf(ResourceNotFoundException.class);
    assertThat(repository.findBySubscriptionId(id).orElseThrow().getDeletedAt()).isNotNull();
  }

  @Test
  void deleteSubscriptionForUnknownIdWithoutIfMatchThrowsResourceNotFoundNotPreconditionRequired() {
    assertThatThrownBy(() -> service.deleteSubscription("sub-does-not-exist", null, OWNER_CALLER))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void deleteSubscriptionForUnknownIdThrowsResourceNotFound() {
    assertThatThrownBy(
            () -> service.deleteSubscription("sub-does-not-exist", "irrelevant", OWNER_CALLER))
        .isInstanceOf(ResourceNotFoundException.class);
  }

  @Test
  void concurrentSubscriptionCreationsNeverAllocateTheSameSubscriptionId() throws Exception {
    int concurrency = 16;
    ExecutorService executor = Executors.newFixedThreadPool(concurrency);
    CountDownLatch ready = new CountDownLatch(concurrency);
    CountDownLatch start = new CountDownLatch(1);

    try {
      List<Future<String>> futures =
          IntStream.range(0, concurrency)
              .<Future<String>>mapToObj(
                  ignored ->
                      executor.submit(
                          () -> {
                            ready.countDown();
                            start.await();
                            SubscriptionResult result =
                                service.createSubscription(
                                    createRequest(
                                        "https://ime.example.com/listener/intent/events", null),
                                    EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB,
                                    OWNER);
                            return result.body().path("id").asText();
                          }))
              .toList();
      ready.await();
      start.countDown();

      List<String> ids = new java.util.ArrayList<>();
      for (Future<String> future : futures) {
        ids.add(future.get(10, TimeUnit.SECONDS));
      }

      // The old repository.count() + 1 strategy let concurrent creates race to read the same
      // count and allocate the same human-readable id; nextval() on a real sequence cannot.
      assertThat(ids).doesNotHaveDuplicates().hasSize(concurrency);
    } finally {
      executor.shutdown();
    }
  }

  @Test
  void concurrentDeleteRequestsWithTheSameIfMatchOnlyOneSucceeds() throws Exception {
    // CR-012: mirrors IntentLifecycleServiceTest's equivalent, including its note on why a loser
    // can legitimately fail via more than one path depending on scheduling -- a genuine race at
    // flush time (ObjectOptimisticLockingFailureException), the ordinary business-level etag check
    // if this thread's read happened after the winner already committed
    // (PreconditionFailedException), or, delete-specific, requireActiveSubscription filtering the
    // record out entirely once it's already soft-deleted (ResourceNotFoundException).
    SubscriptionResult created =
        service.createSubscription(
            createRequest("https://ime.example.com/listener/intent/race", null),
            EventSubscriptionRouteFamily.DOMAIN_INTENT_HUB,
            OWNER);
    String id = created.body().path("id").asText();
    String etag = created.etag();
    int concurrency = 8;
    ExecutorService executor = Executors.newFixedThreadPool(concurrency);
    CountDownLatch ready = new CountDownLatch(concurrency);
    CountDownLatch start = new CountDownLatch(1);
    List<Throwable> failures = new java.util.ArrayList<>();
    int successes = 0;

    try {
      List<Future<?>> futures =
          IntStream.range(0, concurrency)
              .<Future<?>>mapToObj(
                  ignored ->
                      executor.submit(
                          () -> {
                            ready.countDown();
                            start.await();
                            service.deleteSubscription(id, etag, OWNER_CALLER);
                            return null;
                          }))
              .toList();
      ready.await();
      start.countDown();
      for (Future<?> future : futures) {
        try {
          future.get(10, TimeUnit.SECONDS);
          successes++;
        } catch (java.util.concurrent.ExecutionException executionException) {
          failures.add(executionException.getCause());
        }
      }
    } finally {
      executor.shutdown();
    }

    assertThat(successes).isEqualTo(1);
    assertThat(failures).hasSize(concurrency - 1);
    assertThat(failures)
        .allSatisfy(
            failure ->
                assertThat(failure)
                    .isInstanceOfAny(
                        org.springframework.orm.ObjectOptimisticLockingFailureException.class,
                        PreconditionFailedException.class,
                        ResourceNotFoundException.class));
    assertThat(repository.findBySubscriptionId(id).orElseThrow().getDeletedAt()).isNotNull();
  }
}
