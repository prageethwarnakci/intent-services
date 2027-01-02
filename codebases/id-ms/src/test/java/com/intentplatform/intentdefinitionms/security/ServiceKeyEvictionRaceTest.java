package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.functional.support.FakeServiceKeyAliasSource;
import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerAuthenticationManagerResolver;

/**
 * A key that a complete reconciliation finds under none of the three aliases is not accepted
 * afterwards, even where the key store still returns it (issue 1773, review finding CR-001;
 * ID-AC-042 clause i; ID MS Specification section 3.15, Service JWT). The tests run the
 * deployed-tier wiring as the service builds it (the decoder, the key cache, the lookup gate and
 * the reconciliation), over an in-process key source that can pause a lookup after the source has
 * answered and before the answer reaches the cache, and drive the reconciliation by calling it.
 * Tokens are authenticated through the issuer-based resolver the resource-server filter uses. No
 * test sleeps: the pause is a latch.
 *
 * <p>A lookup that began before a complete reconciliation ended, whose key that reconciliation
 * found under no alias, does not cache the key, and its own token is refused too (the proposal,
 * choices of fix round 1).
 */
class ServiceKeyEvictionRaceTest {

  private static final String GREEN = "alias/ime-kms-green-key";
  private static final String BLUE = "alias/ime-kms-blue-key";
  private static final String PURPLE = "alias/ime-kms-purple-key";

  private static final String KID_GREEN = ServiceEs256Tokens.KID_GREEN;
  private static final String KID_BLUE = ServiceEs256Tokens.KID_BLUE;
  private static final String KID_PURPLE = "mrk-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

  /** The key the race is about: readable from the key source, under an alias or not. */
  private static final String KID = "mrk-cccccccccccccccccccccccccccccccc";

  private static final String LISTED = "ic-ms";
  private static final KeyPair PAIR = ServiceEs256Tokens.newKeyPair();

  private final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();

  @AfterEach
  void tearDown() {
    callers.shutdownNow();
  }

  /**
   * A key source that answers from a {@link FakeServicePublicKeySource} and, once {@link
   * #pauseNextAnswer()} is called, holds the next lookup after the source has answered and before
   * the answer is returned, until {@link #resume()}.
   */
  static final class PausingSource implements ServicePublicKeySource {

    final FakeServicePublicKeySource answers = new FakeServicePublicKeySource();
    private final AtomicReference<CountDownLatch> answered = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> resume = new AtomicReference<>();
    private final AtomicReference<CountDownLatch> armed = new AtomicReference<>();

    void pauseNextAnswer() {
      answered.set(new CountDownLatch(1));
      CountDownLatch latch = new CountDownLatch(1);
      resume.set(latch);
      armed.set(latch);
    }

    boolean awaitAnswered() throws InterruptedException {
      return answered.get().await(10, TimeUnit.SECONDS);
    }

    void resume() {
      resume.get().countDown();
    }

    @Override
    public PublicKeyLookup publicKeyFor(String kid) {
      PublicKeyLookup answer = answers.publicKeyFor(kid);
      CountDownLatch hold = armed.getAndSet(null);
      if (hold != null) {
        answered.get().countDown();
        try {
          hold.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return answer;
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  @Import({ServiceJwtDecoderConfiguration.class, ServiceKeyReconciliationConfiguration.class})
  static class DeployedWiring {

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
      return new JwtAuthenticationConverter();
    }

    @Bean
    PausingSource servicePublicKeySource() {
      PausingSource source = new PausingSource();
      source.answers.key(KID_GREEN, PAIR.getPublic());
      source.answers.key(KID_BLUE, PAIR.getPublic());
      source.answers.key(KID_PURPLE, PAIR.getPublic());
      source.answers.key(KID, PAIR.getPublic());
      return source;
    }

    @Bean
    FakeServiceKeyAliasSource serviceKeyAliasSource() {
      return new FakeServiceKeyAliasSource()
          .keyIdBehind(GREEN, KID_GREEN)
          .keyIdBehind(BLUE, KID_BLUE)
          .keyIdBehind(PURPLE, KID_PURPLE);
    }

    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }

    @Bean
    ServiceIssuerNames serviceIssuerNames() {
      return () -> Set.of(LISTED);
    }
  }

  private static ApplicationContextRunner deployedTier() {
    return new ApplicationContextRunner()
        .withPropertyValues(
            "spring.profiles.active=" + ServiceTokenKmsDecoderTest.DEPLOYED_PROFILE,
            // well above the pause, so the gate never gives the paused lookup up
            "intent.security.service-jwt.key-lookup-timeout=30s")
        .withUserConfiguration(DeployedWiring.class);
  }

  private static String token(String kid) {
    return ServiceEs256Tokens.forService(LISTED, kid, PAIR).build();
  }

  private static Authentication authenticate(AssertableApplicationContext context, String token) {
    return context
        .getBean(JwtIssuerAuthenticationManagerResolver.class)
        .resolve(new MockHttpServletRequest())
        .authenticate(new BearerTokenAuthenticationToken(token));
  }

  private static void assertRefused(AssertableApplicationContext context, String token) {
    assertThatThrownBy(() -> authenticate(context, token))
        .isInstanceOf(AuthenticationException.class);
  }

  private static void assertAccepted(AssertableApplicationContext context, String token) {
    assertThat(authenticate(context, token).isAuthenticated()).isTrue();
  }

  /**
   * Starts a token with {@link #KID} whose lookup pauses after the source answered, runs {@code
   * duringThePause} while it is paused, then lets it go on; answers whether its token was accepted.
   */
  private boolean raceTheLookupWith(AssertableApplicationContext context, Runnable duringThePause)
      throws Exception {
    PausingSource source = context.getBean(PausingSource.class);
    source.pauseNextAnswer();
    Future<Boolean> first =
        callers.submit(
            () -> {
              try {
                return authenticate(context, token(KID)).isAuthenticated();
              } catch (AuthenticationException refused) {
                return false;
              }
            });
    assertThat(source.awaitAnswered()).as("the lookup reached the source").isTrue();
    duringThePause.run();
    source.resume();
    return first.get(10, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName(
      "Eviction race: a lookup that began before a complete reconciliation caches no key it found"
          + " under no alias, and a later token is 401 while the source still returns the key")
  void aLookupPausedAcrossACompleteReconciliationCachesNoKeyUnderNoAlias() {
    deployedTier()
        .run(
            context -> {
              ServiceKeyCache cache = context.getBean(ServiceKeyCache.class);
              ServiceKeyReconciliation reconciliation =
                  context.getBean(ServiceKeyReconciliation.class);
              PausingSource source = context.getBean(PausingSource.class);

              boolean firstAccepted =
                  raceTheLookupWith(
                      context,
                      () ->
                          assertThat(reconciliation.reconcile())
                              .as("a complete reconciliation, the kid under no alias")
                              .isTrue());

              assertThat(firstAccepted)
                  .as("the token whose lookup spanned the reconciliation is refused")
                  .isFalse();
              assertThat(cache.cachedKeyIds()).doesNotContain(KID);
              assertRefused(context, token(KID));
              assertThat(cache.cachedKeyIds()).doesNotContain(KID);
              assertThat(source.answers.callsFor(KID))
                  .as("the later token is refused without another lookup")
                  .isEqualTo(1);
              assertThat(source.answers.publicKeyFor(KID).foundKey())
                  .as("the key source still returns the key")
                  .contains(PAIR.getPublic());
            });
  }

  @Test
  @DisplayName(
      "Eviction race: a lookup paused across a complete reconciliation that finds its kid under an"
          + " alias caches the key as usual")
  void aLookupPausedAcrossACompleteReconciliationCachesAKeyUnderAnAlias() {
    deployedTier()
        .run(
            context -> {
              ServiceKeyCache cache = context.getBean(ServiceKeyCache.class);
              ServiceKeyReconciliation reconciliation =
                  context.getBean(ServiceKeyReconciliation.class);
              context.getBean(FakeServiceKeyAliasSource.class).keyIdBehind(BLUE, KID);

              boolean firstAccepted =
                  raceTheLookupWith(context, () -> assertThat(reconciliation.reconcile()).isTrue());

              assertThat(firstAccepted).isTrue();
              assertThat(cache.cachedKeyIds()).contains(KID);
              assertAccepted(context, token(KID));
              assertThat(context.getBean(PausingSource.class).answers.callsFor(KID)).isEqualTo(1);
            });
  }

  @Test
  @DisplayName(
      "Eviction race: a failed reconciliation during the lookup changes nothing, the key is cached")
  void aFailedReconciliationDuringTheLookupChangesNothing() {
    deployedTier()
        .run(
            context -> {
              ServiceKeyCache cache = context.getBean(ServiceKeyCache.class);
              ServiceKeyReconciliation reconciliation =
                  context.getBean(ServiceKeyReconciliation.class);
              context.getBean(FakeServiceKeyAliasSource.class).failRead(BLUE, "InternalFailure");

              boolean firstAccepted =
                  raceTheLookupWith(
                      context,
                      () ->
                          assertThat(reconciliation.reconcile())
                              .as("an incomplete reconciliation")
                              .isFalse());

              assertThat(firstAccepted).isTrue();
              assertThat(cache.cachedKeyIds()).contains(KID);
              assertAccepted(context, token(KID));
            });
  }

  @Test
  @DisplayName(
      "Eviction: a cached key a complete reconciliation evicts is 401 afterwards, though the"
          + " source still returns it, and causes no lookup")
  void anEvictedKeyIsRefusedAfterTheReconciliationThoughTheSourceStillReturnsIt() {
    deployedTier()
        .run(
            context -> {
              ServiceKeyCache cache = context.getBean(ServiceKeyCache.class);
              ServiceKeyReconciliation reconciliation =
                  context.getBean(ServiceKeyReconciliation.class);
              PausingSource source = context.getBean(PausingSource.class);
              assertAccepted(context, token(KID));
              assertThat(cache.cachedKeyIds()).contains(KID);

              assertThat(reconciliation.reconcile()).isTrue();

              assertThat(cache.cachedKeyIds()).doesNotContain(KID);
              assertRefused(context, token(KID));
              assertRefused(context, token(KID));
              assertThat(cache.cachedKeyIds()).doesNotContain(KID);
              assertThat(source.answers.callsFor(KID)).isEqualTo(1);
              assertThat(source.answers.publicKeyFor(KID).foundKey()).contains(PAIR.getPublic());
              // the keys under the aliases are unaffected
              assertAccepted(context, token(KID_GREEN));
            });
  }

  @Test
  @DisplayName(
      "Eviction: a failed reconciliation evicts nothing and sets no key aside; the key stays"
          + " accepted")
  void aFailedReconciliationSetsNoKeyAside() {
    deployedTier()
        .run(
            context -> {
              ServiceKeyCache cache = context.getBean(ServiceKeyCache.class);
              ServiceKeyReconciliation reconciliation =
                  context.getBean(ServiceKeyReconciliation.class);
              assertAccepted(context, token(KID));
              context.getBean(FakeServiceKeyAliasSource.class).failRead(GREEN, "Throttling");

              assertThat(reconciliation.reconcile()).isFalse();

              assertThat(cache.cachedKeyIds()).contains(KID);
              assertAccepted(context, token(KID));
            });
  }

  @Test
  @DisplayName(
      "Eviction: a key set aside is fetched and accepted again once a complete reconciliation"
          + " finds it under an alias")
  void aKeyBackUnderAnAliasIsAcceptedAgainAfterTheNextReconciliation() {
    deployedTier()
        .run(
            context -> {
              ServiceKeyReconciliation reconciliation =
                  context.getBean(ServiceKeyReconciliation.class);
              PausingSource source = context.getBean(PausingSource.class);
              assertAccepted(context, token(KID));
              assertThat(reconciliation.reconcile()).isTrue();
              assertRefused(context, token(KID));

              context.getBean(FakeServiceKeyAliasSource.class).keyIdBehind(PURPLE, KID);
              assertThat(reconciliation.reconcile()).isTrue();

              assertAccepted(context, token(KID));
              assertThat(source.answers.callsFor(KID)).isEqualTo(2);
            });
  }
}
