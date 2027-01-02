package com.intentplatform.intentdefinitionms.authorization.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Reusable group authorisation fixtures (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, capability {@code id-ms-group-authorization-status}).
 * Public so that the {@code authorization}, {@code functional} and later group tests share the same
 * cases without copying rules files.
 *
 * <p>The rules files are plain resources under {@code group-rules/} so that IC MS can copy the very
 * same files and parse them with its own loader. Every file holds the cases the status delta names:
 *
 * <ul>
 *   <li>{@link Fixture#OFF}, {@link Fixture#OBSERVE} and {@link Fixture#ENFORCE}: a valid file of
 *       each mode with two groups bound to different keys: {@link #GROUP_ONE} (role {@code busops})
 *       to {@link #KEY_OF_GROUP_ONE} and {@link #GROUP_TWO} (role {@code devops}) to {@link
 *       #KEY_OF_GROUP_TWO}. {@link #UNBOUND_KEY} is in no group's list, so a create for it by
 *       either group is a create for a key the group is not bound to.
 *   <li>{@link Fixture#WILDCARD_IN_ORDINARY_GROUP}: a wildcard in an entry that is not a platform
 *       entry, which must stop start-up.
 *   <li>{@link Fixture#ROLLBACK_LATER} and {@link Fixture#ROLLBACK_EARLIER}: a rollback applies the
 *       earlier file after the later one; the later file removes {@link #ROLLBACK_REMOVED_KEY} from
 *       {@link #GROUP_ONE}, the earlier file lists it again.
 * </ul>
 */
public final class GroupAuthorizationFixtures {

  public static final String RULES_PATH_PROPERTY = "intent.authorization.group.rules-path";

  /** A group with role {@code busops}, bound to {@link #KEY_OF_GROUP_ONE}. */
  public static final String GROUP_ONE = "g1";

  /** A group with role {@code devops}, bound to {@link #KEY_OF_GROUP_TWO}. */
  public static final String GROUP_TWO = "g2";

  public static final String KEY_OF_GROUP_ONE = "hospital-slice";
  public static final String KEY_OF_GROUP_TWO = "campus-wifi";

  /** A specification key that no group of any fixture lists. */
  public static final String UNBOUND_KEY = "unlisted-slice";

  /** The key {@link Fixture#ROLLBACK_LATER} removes from {@link #GROUP_ONE}. */
  public static final String ROLLBACK_REMOVED_KEY = "campus-wifi";

  /**
   * The key that {@link #GROUP_ONE} (role {@code busops}) and {@link #GROUP_TWO} (role {@code
   * devops}) both hold in the {@code ROLES_*} fixtures: the roles differ and the key is the same.
   */
  public static final String SHARED_KEY = "shared-slice";

  /** A group that holds {@code hubops} and no key in the {@code ROLES_*} fixtures. */
  public static final String GROUP_THREE = "g3";

  /** A group id that no fixture has an entry for. */
  public static final String UNCONFIGURED_GROUP = "no-such-group";

  /**
   * The group of the {@code ASCII_LOOKUP_*} files whose id holds a {@code k}: the entry that a
   * header holding the Kelvin sign (U+212A) would reach if lower-casing folded it into {@code k}.
   * It holds {@code busops} and {@link #KEY_OF_KELVIN_GROUP}.
   */
  public static final String KELVIN_GROUP = "gk1";

  /** The key that only {@link #KELVIN_GROUP} lists in the {@code ASCII_LOOKUP_*} files. */
  public static final String KEY_OF_KELVIN_GROUP = "kelvin-slice";

  /**
   * One rules file of the fixture set.
   *
   * <p>The {@code ROLES_*} files hold {@link #GROUP_ONE} ({@code busops}) and {@link #GROUP_TWO}
   * ({@code devops}), both bound to {@link #SHARED_KEY}, and {@link #GROUP_THREE} ({@code hubops},
   * no key). They differ only in the mode and the unconfigured default; the {@code _DENY} files use
   * {@code deny}, the others {@code coarse-only}.
   */
  public enum Fixture {
    OFF("mode-off.yaml"),
    OBSERVE("mode-observe.yaml"),
    ENFORCE("mode-enforce.yaml"),
    WILDCARD_IN_ORDINARY_GROUP("wildcard-in-ordinary-group.yaml"),
    ROLLBACK_EARLIER("rollback-earlier.yaml"),
    ROLLBACK_LATER("rollback-later.yaml"),
    ROLES_OFF("roles-off.yaml"),
    ROLES_OBSERVE("roles-observe.yaml"),
    ROLES_OBSERVE_DENY("roles-observe-deny.yaml"),
    ROLES_ENFORCE("roles-enforce.yaml"),
    ROLES_ENFORCE_DENY("roles-enforce-deny.yaml"),
    ASCII_LOOKUP_OFF("ascii-lookup-off.yaml"),
    ASCII_LOOKUP_OBSERVE("ascii-lookup-observe.yaml"),
    ASCII_LOOKUP_ENFORCE("ascii-lookup-enforce.yaml");

    private final String fileName;

    Fixture(String fileName) {
      this.fileName = fileName;
    }

    /** The name of the rules file, as it is written into a directory by {@link #writeTo}. */
    public String fileName() {
      return fileName;
    }

    /** The bytes of the rules file exactly as stored. */
    public byte[] bytes() {
      String resource = "/group-rules/" + fileName;
      try (InputStream in = GroupAuthorizationFixtures.class.getResourceAsStream(resource)) {
        if (in == null) {
          throw new IllegalStateException("Missing fixture resource " + resource);
        }
        return in.readAllBytes();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    /**
     * The policy version an instance started with this file reports: the lower-case hexadecimal
     * {@code sha256} of {@link #bytes()}, computed here independently of the service code.
     */
    public String sha256() {
      try {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes()));
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

    /** Writes the file into {@code directory} and returns its path (a rules path for a test). */
    public Path writeTo(Path directory) {
      try {
        return Files.write(directory.resolve(fileName), bytes());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private GroupAuthorizationFixtures() {}

  /**
   * Points the application under a {@code @SpringBootTest} at {@code fixture}: writes it to a
   * temporary file once and registers that path as the rules path.
   */
  public static void registerRulesPath(DynamicPropertyRegistry registry, Fixture fixture) {
    Path file = temporaryCopy(fixture);
    registry.add(RULES_PATH_PROPERTY, file::toString);
  }

  /** A create body that is valid apart from the group binding: the given key and a name. */
  public static String createBody(String specKey) {
    return "{\"specKey\": \"" + specKey + "\", \"name\": \"Group Fixture Spec\"}";
  }

  private static Path temporaryCopy(Fixture fixture) {
    try {
      Path file = Files.createTempFile("group-rules-fixture-", ".yaml");
      file.toFile().deleteOnExit();
      return Files.write(file, fixture.bytes());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
