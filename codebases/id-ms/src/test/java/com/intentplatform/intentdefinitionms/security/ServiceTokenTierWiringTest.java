package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationConfiguration;
import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationProperties;
import com.intentplatform.intentdefinitionms.functional.support.FakeServicePublicKeySource;
import com.intentplatform.intentdefinitionms.functional.support.ServiceEs256Tokens;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * Which decoders each tier starts with, under the real profile files of the service (issue 1773;
 * ID-AC-042 clauses f, h and j; ID MS Specification section 3.15, Service JWT). A full {@code prod}
 * {@code @SpringBootTest} needs a TLS database and a Redis cluster, so the decoder wiring runs in
 * an {@link ApplicationContextRunner} that reads {@code src/main/resources} with the profile of
 * each tier, as {@code DatabaseLockPoolLimitsConfigurationTest} does for the pool settings. Tokens
 * are authenticated through the issuer-based resolver, the one the resource-server filter uses.
 *
 * <p>The {@code local} and {@code kind} profiles keep the normal decoder and verify a service token
 * with the locally configured HS256 key. The {@code prod} profile, which every deployed tier uses,
 * starts without {@code INTENT_SECURITY_JWT_SECRET}, has no normal decoder and verifies a service
 * token ES256 with the public key of its {@code kid}.
 */
class ServiceTokenTierWiringTest {

  private static final String MAIN_RESOURCES = "file:src/main/resources/";
  private static final String LISTED = "ic-ms";

  /** The defaults of {@code application-local.yml}. */
  private static final String LOCAL_SECRET = "intent-definition-ms-local-secret-1234567890";

  private static final String LOCAL_ISSUER = "https://example-oex.local";
  private static final String NORMAL_AUDIENCE = "intent-definition-ms";

  /** The settings of the kind cluster, passed the way its chart passes them. */
  private static final String KIND_SECRET = "kind-cluster-local-hs256-secret-0123456789";

  private static final String KIND_ISSUER = "https://example-oex.kind";

  private static final String KID = ServiceEs256Tokens.KID_GREEN;
  private static final KeyPair GREEN = ServiceEs256Tokens.newKeyPair();

  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(IntentSecurityProperties.class)
  @Import({ServiceJwtDecoderConfiguration.class, SecurityConfig.NormalDecoderConfiguration.class})
  static class DecoderWiring {

    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
      return new JwtAuthenticationConverter();
    }

    @Bean
    ServicePublicKeySource servicePublicKeySource() {
      return new FakeServicePublicKeySource().key(KID, GREEN.getPublic());
    }

    /** The meters the lookup gate of the deployed-tier key cache moves. */
    @Bean
    ServiceKeyMetrics serviceKeyMetrics() {
      return new ServiceKeyMetrics(new SimpleMeterRegistry());
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class ListedName {
    @Bean
    ServiceIssuerNames serviceIssuerNames() {
      return () -> Set.of(LISTED);
    }
  }

  /** The production seam of the listed names over the loaded rules file. */
  @TestConfiguration(proxyBeanMethods = false)
  @EnableConfigurationProperties(GroupAuthorizationProperties.class)
  @Import({GroupAuthorizationConfiguration.class, PolicyServiceIssuerNames.class})
  static class RulesFileNames {
    @Bean
    MeterRegistry meterRegistry() {
      return new SimpleMeterRegistry();
    }
  }

  private static ApplicationContextRunner runner(String profile, Map<String, Object> environment) {
    return new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("testEnvironment", environment)))
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .withPropertyValues(
            "spring.config.location=" + MAIN_RESOURCES, "spring.profiles.active=" + profile)
        .withUserConfiguration(DecoderWiring.class);
  }

  private static Map<String, Object> kindEnvironment() {
    return Map.of(
        "INTENT_SECURITY_JWT_SECRET", KIND_SECRET,
        "INTENT_SECURITY_JWT_ISSUER", KIND_ISSUER,
        "INTENT_SECURITY_JWT_AUDIENCE", NORMAL_AUDIENCE);
  }

  private static Authentication authenticate(ApplicationContext context, String token) {
    JwtIssuerAuthenticationManagerResolver resolver =
        context.getBean(JwtIssuerAuthenticationManagerResolver.class);
    return resolver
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

  private static String es256ServiceToken() {
    return ServiceEs256Tokens.forService(LISTED, KID, GREEN).build();
  }

  private static String normalToken(String secret, String issuer) {
    return ServiceEs256Tokens.forService("functional-tester", null, GREEN)
        .issuer(issuer)
        .audience(NORMAL_AUDIENCE)
        .signedWithHmac(secret)
        .build();
  }

  // ---- prod: no secret, no normal decoder, ES256 only ------------------------------------------

  @Test
  @DisplayName("prod: starts without INTENT_SECURITY_JWT_SECRET and has no normal decoder")
  void theProdProfileStartsWithoutTheSecretAndHasNoNormalDecoder() {
    assumeThat(System.getenv("INTENT_SECURITY_JWT_SECRET"))
        .as("the test JVM must not carry the secret")
        .isNull();

    runner("prod", Map.of())
        .withUserConfiguration(ListedName.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(JwtDecoder.class);
              IntentSecurityProperties properties = context.getBean(IntentSecurityProperties.class);
              assertThat(properties.jwtSecret()).isNull();
              assertThat(properties.issuer()).isNull();
              assertThat(properties.audience()).isNull();
              assertThat(context).hasSingleBean(JwtIssuerAuthenticationManagerResolver.class);
            });
  }

  @Test
  @DisplayName("prod: an ES256 service token is accepted, HS256 and normal tokens are refused")
  void theProdProfileAcceptsOnlyTheEs256ServiceToken() {
    runner("prod", Map.of())
        .withUserConfiguration(ListedName.class)
        .run(
            context -> {
              assertThat(authenticate(context, es256ServiceToken()).isAuthenticated()).isTrue();
              assertRefused(context, hs256ServiceToken(LOCAL_SECRET));
              assertRefused(context, normalToken(LOCAL_SECRET, LOCAL_ISSUER));
            });
  }

  @Test
  @DisplayName("prod: a local key left in the environment brings back neither HS256 nor normal")
  void aLocalKeyLeftInTheProdEnvironmentIsNotUsed() {
    runner("prod", kindEnvironment())
        .withUserConfiguration(ListedName.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(JwtDecoder.class);
              assertThat(authenticate(context, es256ServiceToken()).isAuthenticated()).isTrue();
              assertRefused(context, hs256ServiceToken(KIND_SECRET));
              assertRefused(context, normalToken(KIND_SECRET, KIND_ISSUER));
            });
  }

  // ---- local and kind: the local HS256 key and the normal decoder ------------------------------

  @Test
  @DisplayName("local: the HS256 service token and the normal token are accepted")
  void theLocalProfileAcceptsTheHs256ServiceTokenAndTheNormalToken() {
    runner("local", Map.of())
        .withUserConfiguration(ListedName.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(JwtDecoder.class);
              assertThat(authenticate(context, hs256ServiceToken(LOCAL_SECRET)).isAuthenticated())
                  .isTrue();
              assertThat(
                      authenticate(context, normalToken(LOCAL_SECRET, LOCAL_ISSUER))
                          .isAuthenticated())
                  .isTrue();
            });
  }

  @Test
  @DisplayName("kind: the HS256 service token and the normal token are accepted")
  void theKindProfileAcceptsTheHs256ServiceTokenAndTheNormalToken() {
    runner("kind", kindEnvironment())
        .withUserConfiguration(ListedName.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(JwtDecoder.class);
              assertThat(authenticate(context, hs256ServiceToken(KIND_SECRET)).isAuthenticated())
                  .isTrue();
              assertThat(
                      authenticate(context, normalToken(KIND_SECRET, KIND_ISSUER))
                          .isAuthenticated())
                  .isTrue();
              assertRefused(context, hs256ServiceToken(LOCAL_SECRET));
            });
  }

  @Test
  @DisplayName("kind: an unset local key stops start-up, naming the setting (no default on kind)")
  void theKindProfileStopsStartUpWithoutTheLocalKey() {
    assumeThat(System.getenv("INTENT_SECURITY_JWT_SECRET"))
        .as("the test JVM must not carry the secret")
        .isNull();

    runner(
            "kind",
            Map.of(
                "INTENT_SECURITY_JWT_ISSUER", KIND_ISSUER,
                "INTENT_SECURITY_JWT_AUDIENCE", NORMAL_AUDIENCE))
        .withUserConfiguration(ListedName.class)
        .run(
            context -> {
              assertThat(context).hasFailed();
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessageContaining("intent.security.jwt-secret");
            });
  }

  // ---- clause j: a platform entry chooses the service decoder in every group mode --------------

  private static Path rulesFile(Path directory, String mode) throws IOException {
    String yaml =
        "mode: \""
            + mode
            + "\"\nunconfiguredDefault: coarse-only\ngroups:\n  platform-ic-ms:\n"
            + "    platform: true\n    roles: [devops]\n    specifications: ['*']\n"
            + "    peerIdentities: ["
            + LISTED
            + "]\n";
    return Files.writeString(directory.resolve("rules.yaml"), yaml, StandardCharsets.UTF_8);
  }

  @ParameterizedTest(name = "group mode {0}, profile {1}")
  @CsvSource({
    "off, local",
    "observe, local",
    "enforce, local",
    "off, prod",
    "observe, prod",
    "enforce, prod"
  })
  @DisplayName("Rules file: a platform entry's service name chooses the service decoder, any mode")
  void aPlatformEntryChoosesTheServiceDecoderInEveryGroupMode(
      String mode, String profile, @TempDir Path directory) throws IOException {
    Path file = rulesFile(directory, mode);
    boolean deployed = "prod".equals(profile);

    runner(profile, Map.of())
        .withUserConfiguration(RulesFileNames.class)
        .withPropertyValues("intent.authorization.group.rules-path=" + file)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(ServiceIssuerNames.class).names()).containsExactly(LISTED);
              String serviceToken =
                  deployed ? es256ServiceToken() : hs256ServiceToken(LOCAL_SECRET);
              // Only the service decoder accepts it: its iss is not the normal issuer, and its
              // aud is not the normal audience.
              assertThat(authenticate(context, serviceToken).isAuthenticated()).isTrue();
            });
  }
}
