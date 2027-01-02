package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.functional.support.FakeServiceKeyAliasSource;
import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.util.List;
import java.util.Set;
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
 * A token whose {@code kid} a complete reconciliation set aside is a cache miss and is counted as
 * one in {@code id_ms_service_jwt_key_cache_miss_count} (issue 1773, review finding CR-005;
 * ID-AC-111 names the metric). It is counted once per token, with no key lookup and no count as a
 * rejected {@code kid}, which is kept for the key store's answer that a key does not exist or may
 * not be read. A {@code kid} of the wrong shape is refused by the decoder before the cache, and a
 * cached key is served from the cache: neither counts a miss. The tests run the deployed-tier
 * wiring as the service builds it and drive the reconciliation by calling it.
 */
class ServiceKeySetAsideMissCountTest {

  private static final String CACHE_MISSES = "id_ms_service_jwt_key_cache_miss_count";
  private static final String REJECTED = "id_ms_service_jwt_key_rejected_kid_count";
  private static final String THROTTLED = "id_ms_service_jwt_key_lookup_throttled_count";
  private static final String FAILURES = "id_ms_service_jwt_key_lookup_failure_count";

  private static final String GREEN = "alias/ime-kms-green-key";
  private static final String BLUE = "alias/ime-kms-blue-key";
  private static final String PURPLE = "alias/ime-kms-purple-key";

  private static final String KID_GREEN = ServiceEs256Tokens.KID_GREEN;
  private static final String KID_BLUE = ServiceEs256Tokens.KID_BLUE;
  private static final String KID_PURPLE = "mrk-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

  /** A key KMS returns but that sits under none of the aliases. */
  private static final String KID_OUT = "mrk-dddddddddddddddddddddddddddddddd";

  private static final String LISTED = "ic-ms";
  private static final KeyPair PAIR = ServiceEs256Tokens.newKeyPair();

  @TestConfiguration(proxyBeanMethods = false)
  @Import({ServiceJwtDecoderConfiguration.class, ServiceKeyReconciliationConfiguration.class})
  static class DeployedWiring {

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
      return new JwtAuthenticationConverter();
    }

    @Bean
    FakeServicePublicKeySource servicePublicKeySource() {
      return new FakeServicePublicKeySource()
          .key(KID_GREEN, PAIR.getPublic())
          .key(KID_BLUE, PAIR.getPublic())
          .key(KID_PURPLE, PAIR.getPublic())
          .key(KID_OUT, PAIR.getPublic());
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
        .withPropertyValues("spring.profiles.active=" + ServiceTokenKmsDecoderTest.DEPLOYED_PROFILE)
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

  private static double count(AssertableApplicationContext context, String name) {
    return context.getBean(MeterRegistry.class).get(name).counter().count();
  }

  @Test
  @DisplayName(
      "Set-aside miss: each token with a kid set aside counts one cache miss, with no lookup and"
          + " no rejected-kid count")
  void eachTokenWithASetAsideKidCountsOneCacheMiss() {
    deployedTier()
        .run(
            context -> {
              FakeServicePublicKeySource source = context.getBean(FakeServicePublicKeySource.class);
              assertAccepted(context, token(KID_OUT));
              assertThat(count(context, CACHE_MISSES)).as("its first use").isEqualTo(1.0);
              assertThat(context.getBean(ServiceKeyReconciliation.class).reconcile())
                  .as("a complete reconciliation, the kid under no alias")
                  .isTrue();

              for (int i = 1; i <= 3; i++) {
                assertRefused(context, token(KID_OUT));
                assertThat(count(context, CACHE_MISSES))
                    .as("one more miss for token %d with the kid set aside", i)
                    .isEqualTo(1.0 + i);
              }

              assertThat(source.callsFor(KID_OUT))
                  .as("no lookup after the kid was set aside")
                  .isEqualTo(1);
              assertThat(count(context, REJECTED)).as("not a key store rejection").isZero();
              assertThat(count(context, FAILURES)).isZero();
              assertThat(count(context, THROTTLED)).isZero();
            });
  }

  @Test
  @DisplayName("Set-aside miss: a kid of the wrong shape is refused by the decoder, no miss count")
  void aKidOfTheWrongShapeCountsNoCacheMiss() {
    deployedTier()
        .run(
            context -> {
              for (String kid :
                  List.of(
                      "mrk-0123456789ABCDEF0123456789ABCDEF",
                      "mrk-123",
                      "alias/ime-kms-green-key")) {
                assertRefused(context, token(kid));
              }

              assertThat(count(context, CACHE_MISSES)).isZero();
              assertThat(count(context, REJECTED)).isZero();
              assertThat(context.getBean(FakeServicePublicKeySource.class).totalCalls()).isZero();
            });
  }

  @Test
  @DisplayName(
      "Set-aside miss: a cached key counts no cache miss, before or after a reconciliation")
  void aCachedKeyCountsNoCacheMiss() {
    deployedTier()
        .run(
            context -> {
              assertAccepted(context, token(KID_GREEN));
              assertThat(count(context, CACHE_MISSES)).as("its first use").isEqualTo(1.0);

              assertAccepted(context, token(KID_GREEN));
              assertThat(context.getBean(ServiceKeyReconciliation.class).reconcile()).isTrue();
              assertAccepted(context, token(KID_GREEN));

              assertThat(count(context, CACHE_MISSES)).isEqualTo(1.0);
              assertThat(context.getBean(FakeServicePublicKeySource.class).callsFor(KID_GREEN))
                  .isEqualTo(1);
            });
  }

  @Test
  @DisplayName(
      "Set-aside miss: a cache built over the gate alone counts its set-aside misses on the gate's"
          + " meters")
  void aCacheOverTheGateAloneCountsSetAsideMissesOnTheGateMeters() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    FakeServicePublicKeySource source =
        new FakeServicePublicKeySource().key(KID_OUT, PAIR.getPublic());
    try (ServiceKeyLookupGate gate =
        ServiceKeyLookupGate.of(
            source, new ServiceJwtProperties(null), new ServiceKeyMetrics(registry))) {
      ServiceKeyCache cache = new ServiceKeyCache(gate);
      assertThat(cache.keyFor(KID_OUT)).contains(PAIR.getPublic());
      assertThat(cache.reconciled(Set.of(KID_GREEN, KID_BLUE, KID_PURPLE)))
          .containsExactly(KID_OUT);

      assertThat(cache.keyFor(KID_OUT)).isEmpty();
      assertThat(cache.keyFor(KID_OUT)).isEmpty();

      assertThat(registry.get(CACHE_MISSES).counter().count()).isEqualTo(3.0);
      assertThat(registry.get(REJECTED).counter().count()).isZero();
      assertThat(source.callsFor(KID_OUT)).isEqualTo(1);
    }
  }
}
