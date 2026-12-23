package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Task 101: repository.count() + 1 raced under concurrent hub-subscription creates. Proves the
 * DB-sequence-based replacement produces distinct ids for every concurrent create, with no
 * DataIntegrityViolationException/409.
 */
@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-sub-concurrency;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSpecificationSubscriptionServiceConcurrencyTest {

  private static final int CONCURRENCY = 20;

  @Autowired private IntentSpecificationSubscriptionService service;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  private final ObjectMapper objectMapper = new ObjectMapper();

  // Fixture callbacks below use https://ime.example.com/..., which CallbackUrlValidator's
  // fail-closed DNS guard would otherwise need to resolve for real. Stub only that fixture
  // hostname to a safe public-looking address and delegate every other hostname to the platform
  // resolver, so the validation logic still runs rather than being bypassed.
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
  void concurrentSubscriptionCreatesAllSucceedWithDistinctIds() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(CONCURRENCY);
    CountDownLatch ready = new CountDownLatch(CONCURRENCY);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<String>> futures = new ArrayList<>();

    try {
      for (int i = 0; i < CONCURRENCY; i++) {
        int index = i;
        futures.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  start.await();
                  SecurityContextHolder.getContext()
                      .setAuthentication(
                          new TestingAuthenticationToken("worker-" + index, "ignored"));
                  try {
                    ObjectNode request =
                        objectMapper
                            .createObjectNode()
                            .put("callback", "https://ime.example.com/listener/" + index)
                            .put("@type", "EventSubscription");
                    return service.createSubscription(request).path("id").asText();
                  } finally {
                    SecurityContextHolder.clearContext();
                  }
                }));
      }
      ready.await();
      start.countDown();

      List<String> ids = new ArrayList<>();
      for (Future<String> future : futures) {
        ids.add(future.get(10, TimeUnit.SECONDS));
      }

      assertThat(ids).hasSize(CONCURRENCY);
      assertThat(new HashSet<>(ids)).hasSize(CONCURRENCY);
    } finally {
      executor.shutdown();
    }
  }
}
