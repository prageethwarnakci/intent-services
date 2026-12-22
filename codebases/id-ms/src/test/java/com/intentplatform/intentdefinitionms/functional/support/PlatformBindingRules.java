package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The rules files, group ids and tokens of the service token binding tests (OpenSpec change {@code
 * id-ms-group-authorization-phase-4-peer-and-platform}, tasks 2.1, 2.2 and 2.4). The files are
 * {@code group-rules/platform-binding-*.yaml}.
 */
public final class PlatformBindingRules {

  public static final String ENFORCE = "platform-binding-enforce.yaml";
  public static final String OBSERVE = "platform-binding-observe.yaml";

  /** Wildcard platform entry: role {@code devops}, {@code peerIdentities: [ic-ms]}. */
  public static final String PLATFORM_GROUP = "platform-ic-ms";

  /** Platform entry of {@code other-ms}: role {@code busops}, key {@code hospital-slice}. */
  public static final String LIMITED_PLATFORM_GROUP = "platform-limited";

  /** Platform entry of {@code wide-ms}: roles {@code busops} and {@code devops}, one key. */
  public static final String WIDE_PLATFORM_GROUP = "platform-wide";

  public static final String SERVICE = "ic-ms";
  public static final String WIDE_SERVICE = "wide-ms";
  public static final String OTHER_SERVICE = "other-ms";

  private PlatformBindingRules() {}

  /** Points the application under test at one of the rules files. */
  public static void register(DynamicPropertyRegistry registry, String fileName) {
    try (InputStream in =
        PlatformBindingRules.class.getResourceAsStream("/group-rules/" + fileName)) {
      Path file = Files.createTempFile("platform-binding-", ".yaml");
      file.toFile().deleteOnExit();
      Files.write(file, in.readAllBytes());
      registry.add(GroupAuthorizationFixtures.RULES_PATH_PROPERTY, file::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * A valid service token: {@code iss} and {@code sub} both {@code service}, the service audience.
   */
  public static String serviceToken(String service, String... roles) {
    return ServiceTestTokens.forService(service).roles(List.of(roles)).build();
  }

  /**
   * A token of the normal decoder: {@code iss} is the configured platform issuer and {@code sub} is
   * {@code subject}.
   */
  public static String platformIssuedToken(String subject, String... roles) {
    return GroupTestTokens.withRoles(List.of(roles), subject);
  }
}
