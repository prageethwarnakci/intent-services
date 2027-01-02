package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.authorization.support.PlatformRulesFixture;
import com.intentplatform.intentdefinitionms.security.IntentSecurityProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSObject;
import com.nimbusds.jose.Payload;
import com.nimbusds.jose.crypto.MACSigner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Shared base of the platform binding tests (issue 1774, step 4; ID MS Specification section 3.15,
 * the header contract row "Set by, internal path"; ID-AC-031, ID-AC-032, ID-AC-034). The rules are
 * those of {@link PlatformRulesFixture} for the subclass's mode, with one more platform entry,
 * {@link #OTHER_PLATFORM_GROUP}, whose peer identity is {@link
 * PlatformServiceTokens#OTHER_LISTED_SERVICE}, so a second service name is listed and its tokens
 * reach the service decoder too. Both platform entries hold {@code busops} and the wildcard.
 *
 * <p>Service tokens are those of {@link PlatformServiceTokens}. A token with no roles claim at all
 * is signed here with the secret of the running context, which {@link ServiceTestTokens} cannot
 * mint.
 */
public abstract class PlatformBindingFunctionalTestBase extends GroupBindingFunctionalTestBase {

  public static final String PLATFORM_GROUP = PlatformRulesFixture.PLATFORM_GROUP;
  public static final String PLATFORM_PEER = PlatformServiceTokens.PLATFORM_PEER;
  public static final String ORDINARY_GROUP = PlatformRulesFixture.ORDINARY_GROUP;
  public static final String ORDINARY_KEY = PlatformRulesFixture.ORDINARY_KEY;

  /** A second platform entry, for the other listed service. */
  public static final String OTHER_PLATFORM_GROUP = "plat2";

  public static final String OTHER_SERVICE = PlatformServiceTokens.OTHER_LISTED_SERVICE;

  /** The {@code sub} of a person's token, verified by the normal decoder. */
  public static final String PERSON = "platform-binding-person";

  @Autowired private IntentSecurityProperties securityProperties;

  /** Writes the rules for {@code mode} and registers their path. */
  protected static void registerRules(DynamicPropertyRegistry registry, String mode) {
    String text = rulesText(mode);
    try {
      Path file = Files.createTempFile("platform-binding-" + mode + "-", ".yaml");
      file.toFile().deleteOnExit();
      Files.writeString(file, text, StandardCharsets.UTF_8);
      registry.add("intent.authorization.group.rules-path", file::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The policy version the rules registered for {@code mode} produce. */
  protected static String rulesSha256(String mode) {
    return PlatformRulesFixture.sha256Of(rulesText(mode));
  }

  private static String rulesText(String mode) {
    return PlatformRulesFixture.text(mode)
        + "  "
        + OTHER_PLATFORM_GROUP
        + ":\n"
        + "    roles: [busops]\n"
        + "    platform: true\n"
        + "    peerIdentities: ["
        + OTHER_SERVICE
        + "]\n"
        + "    specifications: ['*']\n";
  }

  /** The platform peer's service token, holding {@code busops}. */
  protected static String boundToken() {
    return PlatformServiceTokens.hs256().build();
  }

  /** The platform peer's service token with the given roles claim. */
  protected static String boundToken(List<String> roles) {
    return PlatformServiceTokens.hs256(roles).build();
  }

  /** A person's token that passes authentication, holding {@code busops}. */
  protected static String personToken() {
    return GroupTestTokens.withRoles(List.of("busops"), PERSON);
  }

  /**
   * A token that passes authentication through the normal decoder, whose {@code sub} is the
   * platform peer and whose {@code iss} is the configured issuer: its {@code iss} differs from its
   * {@code sub}.
   */
  protected static String issDiffersFromSubToken() {
    return GroupTestTokens.withRoles(List.of("busops"), PLATFORM_PEER);
  }

  /** The other listed service's service token, holding {@code busops}. */
  protected static String otherServiceToken() {
    return PlatformServiceTokens.hs256Of(OTHER_SERVICE).build();
  }

  /**
   * A service token of {@code service} that the service decoder accepts and that carries no roles
   * claim at all.
   */
  protected String serviceTokenWithoutRolesClaim(String service) {
    Instant issuedAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("iss", service);
    claims.put("sub", service);
    claims.put("aud", ServiceTestTokens.SERVICE_AUDIENCE);
    claims.put("iat", issuedAt.getEpochSecond());
    claims.put("exp", issuedAt.plusSeconds(600).getEpochSecond());
    JWSObject jws = new JWSObject(new JWSHeader(JWSAlgorithm.HS256), new Payload(claims));
    try {
      jws.sign(new MACSigner(securityProperties.jwtSecret().getBytes(StandardCharsets.UTF_8)));
    } catch (JOSEException e) {
      throw new IllegalStateException("Failed to sign the test token", e);
    }
    return jws.serialize();
  }

  /** A list of the rows named {@code name}. */
  protected static String listPath(String name) {
    return SPEC_BASE + "?offset=0&limit=20&name=" + name;
  }
}
