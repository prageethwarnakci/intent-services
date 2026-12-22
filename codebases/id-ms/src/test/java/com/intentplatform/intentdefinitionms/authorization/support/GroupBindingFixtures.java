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
 * The rules file of the binding tests that the shared {@link GroupAuthorizationFixtures} cannot
 * give: a group that can pass the role rule of a create and owns no key (no {@code specifications}
 * list at all, and an empty one). The shared fixtures keep their files unchanged, so their policy
 * hashes are the same as before; this file is separate and is read like them, from the {@code
 * group-rules} resources.
 */
public final class GroupBindingFixtures {

  private static final String RESOURCE = "/group-rules/binding-enforce.yaml";

  /** A group with role {@code busops}, bound to {@link #BOUND_KEY}. */
  public static final String BOUND_GROUP = "g1";

  public static final String BOUND_KEY = "hospital-slice";

  /** A group with role {@code devops} and no {@code specifications} list. */
  public static final String NO_LIST_GROUP = "nolist";

  /** A group with role {@code busops} and an empty {@code specifications} list. */
  public static final String EMPTY_LIST_GROUP = "emptylist";

  private GroupBindingFixtures() {}

  /** The bytes of the rules file exactly as stored. */
  public static byte[] bytes() {
    try (InputStream in = GroupBindingFixtures.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        throw new IllegalStateException("Missing fixture resource " + RESOURCE);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The policy version an instance started with this file reports. */
  public static String sha256() {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes()));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Points the application under a {@code @SpringBootTest} at the file, written once. */
  public static void registerRulesPath(DynamicPropertyRegistry registry) {
    try {
      Path file = Files.createTempFile("group-binding-rules-", ".yaml");
      file.toFile().deleteOnExit();
      Files.write(file, bytes());
      registry.add(GroupAuthorizationFixtures.RULES_PATH_PROPERTY, file::toString);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
