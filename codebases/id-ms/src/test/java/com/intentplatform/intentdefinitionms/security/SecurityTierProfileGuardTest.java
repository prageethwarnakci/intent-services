package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.security.KeyPair;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtIssuerAuthenticationManagerResolver;

/**
 * The tier of token verification is never ambiguous (issue 1773, review finding CR-002; ID-AC-042:
 * a deployed tier verifies a service token ES256 only, and only {@code local} and {@code kind} keep
 * the normal decoder). A profile of the local tier ({@code local}, {@code kind}, or {@code default}
 * when it is named) stops start-up when any other profile is active with it, so a deployed process
 * started with {@code prod,local} cannot fall back to the locally configured HS256 key and its
 * known default. Each profile alone starts as before, and a process with no profile stays the local
 * tier. The wiring runs as in {@code ServiceTokenTierWiringTest}, under the real profile files of
 * the service.
 */
class SecurityTierProfileGuardTest {

  private static final String MAIN_RESOURCES = "file:src/main/resources/";
  private static final String LISTED = "ic-ms";

  /** The default of {@code application-local.yml}. */
  private static final String LOCAL_SECRET = "intent-definition-ms-local-secret-1234567890";

  private static final String LOCAL_ISSUER = "https://example-oex.local";
  private static final String KIND_SECRET = "kind-cluster-local-hs256-secret-0123456789";
  private static final String KIND_ISSUER = "https://example-oex.kind";
  private static final String NORMAL_AUDIENCE = "intent-definition-ms";

  private static final String KID = ServiceEs256Tokens.KID_GREEN;
  private static final KeyPair GREEN = ServiceEs256Tokens.newKeyPair();

  /** The local key settings in the environment, so no local-tier start fails for their want. */
  private static final Map<String, Object> LOCAL_KEY_ENVIRONMENT =
      Map.of(
          "INTENT_SECURITY_JWT_SECRET", KIND_SECRET,
          "INTENT_SECURITY_JWT_ISSUER", KIND_ISSUER,
          "INTENT_SECURITY_JWT_AUDIENCE", NORMAL_AUDIENCE);

  private static ApplicationContextRunner runner(String... properties) {
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(
                        new SystemEnvironmentPropertySource(
                            "testEnvironment", LOCAL_KEY_ENVIRONMENT)))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues(
            "spring.config.location=" + MAIN_RESOURCES,
            // the local key settings for a start with no profile, where no variable maps to them
            "intent.security.jwt-secret=" + KIND_SECRET,
            "intent.security.issuer=" + KIND_ISSUER,
            "intent.security.audience=" + NORMAL_AUDIENCE)
        .withPropertyValues(properties)
        .withUserConfiguration(Wiring.class, ServiceTokenTierWiringTest.ListedName.class);
  }

  /**
   * The decoder wiring of {@code ServiceTokenTierWiringTest}, over a key source for {@link #GREEN}.
   */
  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(IntentSecurityProperties.class)
  @Import({ServiceJwtDecoderConfiguration.class, SecurityConfig.NormalDecoderConfiguration.class})
  static class Wiring {

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
      return new JwtAuthenticationConverter();
    }

    @Bean
    ServicePublicKeySource servicePublicKeySource() {
      return new FakeServicePublicKeySource().key(KID, GREEN.getPublic());
    }

    @Bean
    ServiceKeyMetrics serviceKeyMetrics() {
      return new ServiceKeyMetrics(new SimpleMeterRegistry());
    }
  }

  private static ApplicationContextRunner withProfiles(String profiles) {
    return runner("spring.profiles.active=" + profiles);
  }

  private static Authentication authenticate(ApplicationContext context, String token) {
    return context
        .getBean(JwtIssuerAuthenticationManagerResolver.class)
        .resolve(new MockHttpServletRequest())
        .authenticate(new BearerTokenAuthenticationToken(token));
  }

  private static void assertRefused(ApplicationContext context, String token) {
    assertThatThrownBy(() -> authenticate(context, token))
        .isInstanceOf(AuthenticationException.class);
  }

  private static String hs256ServiceToken(String secret) {
    return ServiceEs256Tokens.forService(LISTED, null, GREEN).signedWithHmac(secret).build();
  }

  private static String hs256ServiceTokenWithKid(String secret) {
    return ServiceEs256Tokens.forService(LISTED, KID, GREEN).signedWithHmac(secret).build();
  }

  private static String normalToken(String secret, String issuer) {
    return ServiceEs256Tokens.forService("functional-tester", null, GREEN)
        .issuer(issuer)
        .audience(NORMAL_AUDIENCE)
        .signedWithHmac(secret)
        .build();
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "prod,local",
        "local,prod",
        "prod,kind",
        "kind,prod",
        "local,kind",
        "kind,local",
        "default,prod",
        "prod,default",
        "local,default",
        "deployed-tier-test,local",
        "prod,local,kind"
      })
  @DisplayName("Tier guard: a local-tier profile with any other profile stops start-up, by name")
  void aLocalTierProfileWithAnyOtherProfileStopsStartUp(String profiles) {
    withProfiles(profiles)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .isInstanceOf(IllegalStateException.class)
                  .hasMessageContaining("[" + profiles.replace(",", ", ") + "]")
                  .hasMessageContaining("must be the only active profile");
            });
  }

  @Test
  @DisplayName("Tier guard: default profiles that mix the local tier with another stop start-up")
  void mixedDefaultProfilesStopStartUp() {
    runner("spring.profiles.default=local,prod")
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageContaining("[local, prod]");
            });
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"local", "kind", "prod", "default"})
  @DisplayName("Tier guard: each profile alone starts")
  void eachProfileAloneStarts(String profile) {
    withProfiles(profile).run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  @DisplayName("Tier guard: a process with no profile starts on the local tier")
  void noProfileStartsOnTheLocalTier() {
    runner()
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(JwtDecoder.class);
              assertThat(authenticate(context, hs256ServiceToken(KIND_SECRET)).isAuthenticated())
                  .isTrue();
            });
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"prod", "prod,extra", "extra,prod", "deployed-tier-test", "extra"})
  @DisplayName(
      "Tier guard: every start on a deployed tier, one profile or several, refuses every HS256"
          + " token and accepts ES256")
  void noHs256TokenIsAcceptedOnAnyDeployedTierThatStarts(String profiles) {
    withProfiles(profiles)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(JwtDecoder.class);
              for (String secret : new String[] {LOCAL_SECRET, KIND_SECRET}) {
                assertRefused(context, hs256ServiceToken(secret));
                assertRefused(context, hs256ServiceTokenWithKid(secret));
                assertRefused(context, normalToken(secret, LOCAL_ISSUER));
                assertRefused(context, normalToken(secret, KIND_ISSUER));
              }
              assertThat(
                      authenticate(
                              context, ServiceEs256Tokens.forService(LISTED, KID, GREEN).build())
                          .isAuthenticated())
                  .isTrue();
            });
  }
}
