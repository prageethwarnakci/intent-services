package com.intentplatform.intentcontrollerms.authorization;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Shared inputs for the group rules file tests (OpenSpec change {@code
 * ic-ms-group-authorization-build}, slice C; ADR-021 sections 6.2 to 6.4). Not a test class: the
 * name does not end in {@code Test}.
 */
final class GroupRulesFixtures {

  /** What the chart renders when no values are supplied (spec: chart, "No values"). */
  static final String OFF_FILE = "mode: off\nunconfiguredDefault: coarse-only\n";

  /**
   * The example of ADR-021 section 6.4, as a platform team would write it, with the one
   * ServiceAccount name that IC MS accepts in a platform entry.
   */
  static final String ADR_SAMPLE =
      """
      mode: enforce
      unconfiguredDefault: coarse-only
      groups:
        group1:
          roles: [busops]
          specifications: [hospital-slice]
          intents: [hospital-slice]
        campus-runtime:
          roles: [busops, devops]
          intents: [hospital-slice, campus-wifi]
        slice-governance:
          roles: [devops]
          specifications: [hospital-slice, campus-wifi]
        event-observer:
          roles: [hubops]
        platform:
          platform: true
          roles: [devops]
          specifications: ['*']
          peerIdentities:
            - ic-ms
      """;

  private GroupRulesFixtures() {}

  static String header(String mode, String unconfiguredDefault) {
    return "mode: " + mode + "\nunconfiguredDefault: " + unconfiguredDefault + "\n";
  }

  /** A complete file with mode {@code observe} and the one group, whose body is {@code entry}. */
  static String fileWithGroup(String groupId, String entry) {
    return header("observe", "coarse-only") + "groups:\n  " + groupId + ":\n" + indent(entry, 4);
  }

  /** The same, for a group id that needs quoting in YAML. */
  static String fileWithQuotedGroup(String groupId, String entry) {
    return fileWithGroup("\"" + groupId + "\"", entry);
  }

  /**
   * A complete file whose one group, {@code mesh-lookup}, is a platform entry holding {@code
   * peerIdentities} (a YAML value written as given, for example {@code [ic-ms]}) and {@code
   * specifications: ['*']}.
   */
  static String fileWithPlatformEntry(String peerIdentities) {
    return fileWithGroup(
        "mesh-lookup",
        "platform: true\nroles: [devops]\nspecifications: ['*']\npeerIdentities: "
            + peerIdentities);
  }

  /** The same platform entry with no {@code peerIdentities} key at all. */
  static String fileWithPlatformEntryWithoutPeerIdentities() {
    return fileWithGroup("mesh-lookup", "platform: true\nroles: [devops]\nspecifications: ['*']");
  }

  static String indent(String text, int spaces) {
    String pad = " ".repeat(spaces);
    StringBuilder out = new StringBuilder();
    for (String line : text.split("\n", -1)) {
      if (!line.isEmpty()) {
        out.append(pad).append(line);
      }
      out.append('\n');
    }
    // split(-1) yields a trailing empty element for text ending in a newline; keep one newline.
    return out.toString().replaceAll("\n+$", "\n");
  }

  static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  static GroupPolicy load(String yaml) {
    return GroupRulesLoader.load(utf8(yaml));
  }

  /** The independent oracle for the policy version: lower-case hexadecimal sha256 of the bytes. */
  static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static Path write(Path directory, String fileName, String yaml) {
    return write(directory, fileName, utf8(yaml));
  }

  static Path write(Path directory, String fileName, byte[] content) {
    try {
      return Files.write(directory.resolve(fileName), content);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
