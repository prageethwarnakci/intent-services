package com.intentplatform.intentcontrollerms.authorization.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The rules files that IC MS and ID MS share (OpenSpec change {@code
 * ic-ms-group-authorization-build}, task 2.2; design part C, "Same file, own code" and the
 * validator Decision 6). Both services' chart validators render their chart and compare the {@code
 * rules.yaml} with these committed files byte for byte, so these files are the one place where "the
 * same bytes give the same hash in both services" is written down.
 *
 * <p>The files are read in place from the chart fixture directory of the repository, relative to
 * the IC MS codebase directory (the working directory of the Maven test run); they are never copied
 * into IC MS and never edited by a test.
 *
 * <ul>
 *   <li>{@link Fixture#NO_VALUES}: what both charts render with no {@code groupAuthorization}
 *       values: {@code mode: "off"} and {@code unconfiguredDefault: coarse-only}.
 *   <li>{@link Fixture#SAMPLE_VALUES}: what both charts render for the sample values: mode {@code
 *       enforce}, {@code unconfiguredDefault: deny}, an ordinary group, a governance group and the
 *       platform group {@code platform-ic-ms} whose {@code peerIdentities} lists the one name
 *       {@code ic-ms}.
 * </ul>
 */
public final class GroupAuthorizationFixtures {

  /** The shared chart fixture directory, relative to the IC MS codebase directory. */
  public static final Path FIXTURE_DIRECTORY = Path.of("../../sdd/validation/fixtures/id-ms-chart");

  /** One rules file of the shared set, with the {@code sha256} pinned as a literal. */
  public enum Fixture {
    NO_VALUES(
        "rules-no-values.yaml", "14d3983e72e3cafcbc5ebc2514015b27f7de6db1c7b72fe85ba374ca03331e36"),
    SAMPLE_VALUES(
        "rules-sample-values.yaml",
        "c9ecf9e93d784c3ea794f0129119282453bdeb6ac3aab26c41c86f28021e66ed");

    private final String fileName;
    private final String pinnedSha256;

    Fixture(String fileName, String pinnedSha256) {
      this.fileName = fileName;
      this.pinnedSha256 = pinnedSha256;
    }

    public String fileName() {
      return fileName;
    }

    /**
     * The full {@code sha256} of the committed file, 64 lower-case hexadecimal characters, written
     * here as a literal: computed outside the service code (with {@code sha256sum}) so that a wrong
     * computation in the loader cannot agree with it, and so that an edit of the shared file shows
     * up as a failing pin in this module as well as in the ID MS one.
     */
    public String pinnedSha256() {
      return pinnedSha256;
    }

    /** The path of the shared file, the one {@link #bytes()} reads. */
    public Path path() {
      return FIXTURE_DIRECTORY.resolve(fileName);
    }

    /** The bytes of the shared file exactly as committed. */
    public byte[] bytes() {
      Path file = path();
      try {
        return Files.readAllBytes(file);
      } catch (IOException e) {
        throw new UncheckedIOException(
            "The shared chart fixture "
                + file.toAbsolutePath().normalize()
                + " cannot be read: run the tests from the IC MS codebase directory of a full"
                + " checkout",
            e);
      }
    }

    /** The {@code sha256} of {@link #bytes()}, computed here independently of the service code. */
    public String sha256() {
      try {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes()));
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private GroupAuthorizationFixtures() {}
}
