package com.intentplatform.intentdefinitionms.security;

import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.PROTECTED_ROUTE;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertAccepted;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.assertGovernedUnauthorized;
import static com.intentplatform.intentdefinitionms.functional.support.ServiceTokenRequests.callWith;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.intentplatform.intentdefinitionms.functional.support.FakeServiceKeyAliasSource;
import com.intentplatform.intentdefinitionms.functional.support.HeldServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ListedServiceIssuerNames;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRepository;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import io.micrometer.core.instrument.MeterRegistry;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * A flood of service tokens with unknown key ids, over HTTP, through the whole application on a
 * deployed tier (issue 1773; ID-AC-111; ID MS Specification section 3.15, Service JWT). The lookup
 * settings are the defaults of {@code application.yml}: four lookups at once and ten started a
 * second. Every token of the flood is the governed {@code 401}, the same status, challenge, headers
 * and body as every other authentication failure, and no {@code 401} writes an audit record. A
 * token whose key is already cached is accepted during the flood: a cached key meets no bound.
 *
 * <p>The profile is the one of {@code ServiceTokenKmsDecoderTest}, a deployed tier without the
 * production guards of {@code prod}. The key source is held open by the test, on the real clock.
 */
@SpringBootTest(
    properties = {
      "intent.security.jwt-secret=",
      "intent.security.issuer=",
      "intent.security.audience=",
      // A deployed tier needs the gateway identity to start (ID-AC-142).
      "intent.security.gateway.identity=" + XForwardedClientCert.GATEWAY_IDENTITY
    })
@AutoConfigureMockMvc
@ActiveProfiles(ServiceTokenKmsDecoderTest.DEPLOYED_PROFILE)
@Import({
  SecurityConfigTest.PrivateController.class,
  ListedServiceIssuerNames.Config.class,
  ServiceKeyLookupFloodHttpTest.KeySource.class
})
class ServiceKeyLookupFloodHttpTest {

  private static final String LISTED = ListedServiceIssuerNames.LISTED_SERVICE;
  private static final int MAX_CONCURRENT = 4;
  private static final int MAX_PER_SECOND = 10;
  private static final String CACHE_MISSES = "id_ms_service_jwt_key_cache_miss_count";
  private static final String THROTTLED = "id_ms_service_jwt_key_lookup_throttled_count";

  private static final HeldServicePublicKeySource SOURCE =
      new HeldServicePublicKeySource(System::nanoTime);

  @TestConfiguration(proxyBeanMethods = false)
  static class KeySource {
    @Bean
    @Primary
    ServicePublicKeySource servicePublicKeySource() {
      return SOURCE;
    }

    /** No alias is read in these tests: the reconciliation job is not driven here. */
    @Bean
    @Primary
    ServiceKeyAliasSource serviceKeyAliasSource() {
      return new FakeServiceKeyAliasSource();
    }
  }

  @Autowired private MockMvc mockMvc;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private IdMsAuditRepository auditRepository;

  private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void tearDown() {
    SOURCE.release();
    callers.shutdownNow();
  }

  private static String freshKid() {
    return "mrk-" + UUID.randomUUID().toString().replace("-", "");
  }

  private double count(String name) {
    return meterRegistry.get(name).counter().count();
  }

  private record Call(String correlationId, Future<ResultActions> answer) {}

  /** Sends one request per key id, all at once, each with a correlation id of its own. */
  private List<Call> floodWith(List<String> kids, KeyPair signer) {
    CountDownLatch go = new CountDownLatch(1);
    List<Call> calls = new ArrayList<>();
    for (String kid : kids) {
      String token = ServiceEs256Tokens.forService(LISTED, kid, signer).build();
      String correlationId = "lookup-flood-" + UUID.randomUUID();
      calls.add(
          new Call(
              correlationId,
              callers.submit(
                  () -> {
                    go.await();
                    return mockMvc.perform(
                        get(PROTECTED_ROUTE)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                            .header(CorrelationIdFilter.HEADER_NAME, correlationId));
                  })));
    }
    go.countDown();
    return calls;
  }

  private static void awaitDone(List<Call> calls, int expected) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (calls.stream().filter(call -> call.answer().isDone()).count() < expected) {
      assertThat(System.nanoTime()).as("answers in time").isLessThan(deadline);
      Thread.yield();
    }
  }

  private static List<String> freshKids(int count) {
    List<String> kids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      kids.add(freshKid());
    }
    return kids;
  }

  @Test
  @DisplayName("Flood over HTTP: unknown kids are governed 401s, with no audit record")
  void aFloodOfUnknownKidsOverHttpIsAGoverned401WithNoAuditRecord() throws Exception {
    KeyPair green = ServiceEs256Tokens.newKeyPair();
    String cachedKid = freshKid();
    SOURCE.key(cachedKid, green.getPublic());
    assertAccepted(mockMvc, ServiceEs256Tokens.forService(LISTED, cachedKid, green).build());
    int callsBefore = SOURCE.totalCalls();
    double throttledBefore = count(THROTTLED);
    int flood = 120;

    // The lookups are held: at most four run, every other request is answered at once.
    SOURCE.holdLookups();
    List<Call> calls = floodWith(freshKids(flood), ServiceEs256Tokens.newKeyPair());
    awaitDone(calls, flood - MAX_CONCURRENT);
    assertThat(SOURCE.totalCalls() - callsBefore).isPositive();
    assertThat(SOURCE.mostInFlight()).isLessThanOrEqualTo(MAX_CONCURRENT);

    // A cached key is verified while every lookup is in use.
    assertAccepted(mockMvc, ServiceEs256Tokens.forService(LISTED, cachedKid, green).build());

    SOURCE.release();
    awaitDone(calls, flood);
    // Lookups answer at once now; a second flood still starts no more than the rate allows.
    List<Call> second = floodWith(freshKids(flood), ServiceEs256Tokens.newKeyPair());
    awaitDone(second, flood);
    calls.addAll(second);

    for (Call call : calls) {
      assertGovernedUnauthorized(call.answer().get(10, TimeUnit.SECONDS));
    }
    assertThat(SOURCE.mostInFlight()).isLessThanOrEqualTo(MAX_CONCURRENT);
    assertThat(SOURCE.mostStartedInOneSecond()).isLessThanOrEqualTo(MAX_PER_SECOND);
    int lookups = SOURCE.totalCalls() - callsBefore;
    assertThat(count(THROTTLED) - throttledBefore).isEqualTo(2.0 * flood - lookups);

    Set<String> floodIds = calls.stream().map(Call::correlationId).collect(Collectors.toSet());
    assertThat(auditRepository.findAll())
        .as("a request answered 401 writes no audit record")
        .noneMatch(record -> floodIds.contains(record.getCorrelationId()));
  }

  @Test
  @DisplayName("Flood over HTTP: a kid of the wrong shape causes no lookup and no miss count")
  void aKidOfTheWrongShapeOverHttpCausesNoLookupAndNoMissCount() throws Exception {
    KeyPair signer = ServiceEs256Tokens.newKeyPair();
    int callsBefore = SOURCE.totalCalls();
    double missesBefore = count(CACHE_MISSES);

    for (String kid :
        List.of("mrk-0123456789ABCDEF0123456789ABCDEF", "mrk-0123", "alias/ime-kms-green-key")) {
      SOURCE.key(kid, signer.getPublic());
      assertGovernedUnauthorized(
          callWith(mockMvc, ServiceEs256Tokens.forService(LISTED, kid, signer).build()));
    }

    assertThat(SOURCE.totalCalls()).isEqualTo(callsBefore);
    assertThat(count(CACHE_MISSES)).isEqualTo(missesBefore);
  }
}
