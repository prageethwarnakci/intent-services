package com.intentplatform.intentdefinitionms.authorization.support;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * The rules files of the unique-id tests (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, task 2.22, ID-AC-043): two groups, {@link
 * #FIRST_GROUP} bound to the first key of each pair and {@link #SECOND_GROUP} to the second, where
 * the two keys of a pair derive the same plain id ({@code x.wifi} and {@code x-wifi} give the slug
 * {@code x-wifi}). The shared {@link GroupAuthorizationFixtures} keep their files and their policy
 * hashes unchanged; these files are separate and are read like them from the {@code group-rules}
 * resources.
 *
 * <p>The keys are listed in the files, so a test takes a pair by its purpose and the mode: the
 * purposes below are the only ones the files list.
 */
public final class GroupUniqueIdFixtures {

  /** A group with {@code busops} and {@code devops}, bound to the first key of every pair. */
  public static final String FIRST_GROUP = "uid1";

  /** A group with {@code busops} and {@code devops}, bound to the second key of every pair. */
  public static final String SECOND_GROUP = "uid2";

  /** The prefix of every key the unique-id tests use, so a test can remove all of its rows. */
  public static final String KEY_PREFIX = "uid-";

  /** The purposes a mode lists a pair for. */
  public static final String PUT = "put";

  public static final String PATCH = "patch";
  public static final String MIRROR = "mirror";

  /** A mode of the unique-id tests: its rules file and the tag in its keys. */
  public enum Mode {
    ENFORCE("unique-id-enforce.yaml", "enf"),
    OBSERVE("unique-id-observe.yaml", "obs");

    private final String fileName;
    private final String tag;

    Mode(String fileName, String tag) {
      this.fileName = fileName;
      this.tag = tag;
    }

    /**
     * The first key of the pair of {@code purpose}: it holds a dot where the second has a hyphen.
     */
    public String firstKey(String purpose) {
      return KEY_PREFIX + tag + "-" + purpose + ".wifi";
    }

    /** The second key of the pair of {@code purpose}. */
    public String secondKey(String purpose) {
      return KEY_PREFIX + tag + "-" + purpose + "-wifi";
    }

    /** The bytes of the rules file exactly as stored. */
    public byte[] bytes() {
      String resource = "/group-rules/" + fileName;
      try (InputStream in = GroupUniqueIdFixtures.class.getResourceAsStream(resource)) {
        if (in == null) {
          throw new IllegalStateException("Missing fixture resource " + resource);
        }
        return in.readAllBytes();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    /** Points the application under a {@code @SpringBootTest} at the file, written once. */
    public void registerRulesPath(DynamicPropertyRegistry registry) {
      try {
        Path file = Files.createTempFile("group-unique-id-rules-", ".yaml");
        file.toFile().deleteOnExit();
        Files.write(file, bytes());
        registry.add(GroupAuthorizationFixtures.RULES_PATH_PROPERTY, file::toString);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }

  private GroupUniqueIdFixtures() {}
}
