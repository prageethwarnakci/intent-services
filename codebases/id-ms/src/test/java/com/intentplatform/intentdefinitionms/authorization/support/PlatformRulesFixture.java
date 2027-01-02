package com.intentplatform.intentdefinitionms.authorization.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A rules file with a platform entry and an ordinary entry, beside {@link
 * GroupAuthorizationFixtures} (OpenSpec change {@code feat-1774-platform-binding-gateway-calls}).
 * The text is generated for a mode, so one fixture serves the tests of every mode.
 *
 * <ul>
 *   <li>{@link #PLATFORM_GROUP}: a platform entry, one peer identity {@link #PLATFORM_PEER}, the
 *       role {@code busops}, the wildcard for specifications and intents.
 *   <li>{@link #ORDINARY_GROUP}: an ordinary entry, the role {@code busops}, bound to {@link
 *       #ORDINARY_KEY}.
 *   <li>{@link #DEVOPS_GROUP}: an ordinary entry with the role {@code devops} and no key.
 * </ul>
 */
public final class PlatformRulesFixture {

  public static final String PLATFORM_GROUP = "plat1";
  public static final String PLATFORM_PEER = "busops-svc";
  public static final String ORDINARY_GROUP = "ord1";
  public static final String ORDINARY_KEY = "ordinary-slice";
  public static final String DEVOPS_GROUP = "dev1";

  private PlatformRulesFixture() {}

  /** The rules text for {@code mode}: {@code off}, {@code observe} or {@code enforce}. */
  public static String text(String mode) {
    return "mode: "
        + mode
        + "\n"
        + "unconfiguredDefault: coarse-only\n"
        + "groups:\n"
        + "  "
        + PLATFORM_GROUP
        + ":\n"
        + "    roles: [busops]\n"
        + "    platform: true\n"
        + "    peerIdentities: ["
        + PLATFORM_PEER
        + "]\n"
        + "    specifications: ['*']\n"
        + "    intents: ['*']\n"
        + "  "
        + ORDINARY_GROUP
        + ":\n"
        + "    roles: [busops]\n"
        + "    specifications: ["
        + ORDINARY_KEY
        + "]\n"
        + "    intents: ["
        + ORDINARY_KEY
        + "]\n"
        + "  "
        + DEVOPS_GROUP
        + ":\n"
        + "    roles: [devops]\n";
  }

  /** The SHA-256 of the rules text for {@code mode}, as lower-case hex: the policy version. */
  public static String sha256(String mode) {
    return sha256Of(text(mode));
  }

  /** The SHA-256 of {@code content} encoded as UTF-8, as lower-case hex. */
  public static String sha256Of(String content) {
    try {
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(content.getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A file holding no group entry at all, in {@code mode}. */
  public static String noEntriesText(String mode) {
    return "mode: " + mode + "\nunconfiguredDefault: coarse-only\n";
  }

  /** Writes the rules for {@code mode} into {@code directory} and returns the path. */
  public static Path writeTo(Path directory, String mode) {
    return write(directory.resolve("platform-" + mode + ".yaml"), text(mode));
  }

  /** Writes the file with no entries for {@code mode} into {@code directory}. */
  public static Path writeNoEntriesTo(Path directory, String mode) {
    return write(directory.resolve("no-entries-" + mode + ".yaml"), noEntriesText(mode));
  }

  private static Path write(Path file, String content) {
    try {
      return Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
