package com.intentplatform.intentdefinitionms.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.XForwardedClientCert;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The start-up check of the gateway identity setting, {@code INTENT_SECURITY_GATEWAY_IDENTITY}
 * (ID-AC-142, the start-up clauses; issue 1774, step 3; ID MS Specification section 3.15, Gateway
 * call). The profile files of {@code src/main/resources} are read with the profile of each tier,
 * and the setting is passed as an environment variable, the way a chart passes it.
 *
 * <p>Outside the {@code local} development profile the setting is required: the {@code kind}
 * profile and every deployed tier stop start-up without it. A process with no profile counts as
 * {@code local} (decision D5). A set value must be a mesh identity, {@code spiffe://} and a path
 * with no whitespace or control character, of at most 512 characters (decision D2), in every
 * profile.
 */
class GatewayIdentityStartupTest {

  private static final String MAIN_RESOURCES = "file:src/main/resources/";
  private static final String IDENTITY = XForwardedClientCert.GATEWAY_IDENTITY;

  /** The profile files, the profile (null for none) and the setting as an environment variable. */
  private static ApplicationContextRunner runner(String profile, String identity) {
    Map<String, Object> environment = new HashMap<>();
    if (identity != null) {
      environment.put(GatewayIdentity.SETTING, identity);
    }
    ApplicationContextRunner runner =
        new ApplicationContextRunner()
            .withInitializer(
                context ->
                    context
                        .getEnvironment()
                        .getPropertySources()
                        .addFirst(
                            new SystemEnvironmentPropertySource("testEnvironment", environment)))
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues("spring.config.location=" + MAIN_RESOURCES)
            .withUserConfiguration(GatewayCallConfiguration.class);
    return profile == null
        ? runner
        : runner.withPropertyValues("spring.profiles.active=" + profile);
  }

  private static void assertStartUpFailsNamingTheSetting(String profile, String identity) {
    runner(profile, identity)
        .run(
            context -> {
              assertThat(context).hasFailed();
              Throwable root = context.getStartupFailure();
              while (root.getCause() != null) {
                root = root.getCause();
              }
              assertThat(root).isInstanceOf(IllegalStateException.class);
              assertThat(root.getMessage()).contains(GatewayIdentity.SETTING);
              // The value is not repeated; the scheme alone is part of the rule the message states.
              if (identity != null && identity.strip().length() > "spiffe://".length()) {
                assertThat(root.getMessage()).doesNotContain(identity.strip());
              }
            });
  }

  private static void assertStartsWith(String profile, String identity) {
    runner(profile, identity)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context.getBean(GatewayIdentity.class).value()).contains(identity);
            });
  }

  // ---- unset ------------------------------------------------------------------------------------

  @ParameterizedTest(name = "profile {0}")
  @ValueSource(strings = {"prod", "kind", "dev", "prod,kind"})
  @DisplayName("Start-up fails when the identity is unset outside the local profile")
  void startUpFailsWhenTheIdentityIsUnsetOutsideLocal(String profile) {
    assertStartUpFailsNamingTheSetting(profile, null);
    assertStartUpFailsNamingTheSetting(profile, "");
    assertStartUpFailsNamingTheSetting(profile, "   ");
  }

  @Test
  @DisplayName("Under local, or with no profile, no identity is needed and none is recognised")
  void underLocalAndDefaultNoIdentityIsNeeded() {
    for (String profile : new String[] {"local", null}) {
      runner(profile, null)
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(context.getBean(GatewayIdentity.class).value()).isEmpty();
              });
    }
  }

  @Test
  @DisplayName("Local together with another profile needs the identity")
  void localTogetherWithAnotherProfileNeedsTheIdentity() {
    assertStartUpFailsNamingTheSetting("local,prod", null);
  }

  // ---- read
  // ---------------------------------------------------------------------------------------

  @Test
  @DisplayName("The kind profile reads the setting")
  void theKindProfileReadsTheSetting() {
    assertStartsWith("kind", IDENTITY);
  }

  @Test
  @DisplayName("A deployed tier, and the local profile, read the setting")
  void aDeployedTierAndTheLocalProfileReadTheSetting() {
    assertStartsWith("prod", IDENTITY);
    assertStartsWith("local", IDENTITY);
    assertStartsWith(null, IDENTITY);
  }

  // ---- shape ------------------------------------------------------------------------------------

  @ParameterizedTest(name = "profile {0}")
  @ValueSource(strings = {"prod", "kind", "local"})
  @DisplayName("Start-up fails for an identity longer than 512 characters; 512 is accepted")
  void startUpFailsForAnIdentityLongerThan512Characters(String profile) {
    String prefix = "spiffe://cluster.local/ns/gateway/sa/";
    String exactly512 = prefix + "g".repeat(GatewayIdentity.MAX_LENGTH - prefix.length());
    assertThat(exactly512).hasSize(512);

    assertStartsWith(profile, exactly512);
    assertStartUpFailsNamingTheSetting(profile, exactly512 + "g");
  }

  static Stream<Arguments> notMeshIdentities() {
    return Stream.of(
        Arguments.of("a bare name", "tmf-gateway"),
        Arguments.of("another scheme", "https://cluster.local/ns/gateway/sa/tmf-gateway"),
        Arguments.of("the scheme in upper case", "SPIFFE://cluster.local/ns/gateway/sa/gw"),
        Arguments.of("the scheme alone", "spiffe://"),
        Arguments.of("a missing slash", "spiffe:/cluster.local/ns/gateway/sa/gw"),
        Arguments.of("a leading space", " " + IDENTITY),
        Arguments.of("a trailing space", IDENTITY + " "),
        Arguments.of("a space inside", "spiffe://cluster.local/ns/gate way/sa/gw"),
        Arguments.of("a tab", "spiffe://cluster.local/ns/gateway\t/sa/gw"),
        Arguments.of("a line feed", IDENTITY + "\n"),
        Arguments.of("a NUL", "spiffe://cluster.local/ns/gateway/sa/gw\u0000"),
        Arguments.of("a DEL", "spiffe://cluster.local/ns/gateway/sa/gw\u007F"),
        Arguments.of("a no-break space", "spiffe://cluster.local/ns/gate\u00A0way/sa/gw"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("notMeshIdentities")
  @DisplayName("Start-up fails for a value that is not a mesh identity, in every profile")
  void startUpFailsForAValueThatIsNotAMeshIdentity(String name, String value) {
    for (String profile : new String[] {"prod", "kind", "local", null}) {
      assertStartUpFailsNamingTheSetting(profile, value);
    }
  }
}
