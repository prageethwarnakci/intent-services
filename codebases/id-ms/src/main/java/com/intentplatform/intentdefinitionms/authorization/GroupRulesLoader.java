package com.intentplatform.intentdefinitionms.authorization;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Mode;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.Role;
import com.intentplatform.intentdefinitionms.authorization.GroupPolicy.UnconfiguredDefault;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the group rules file once and builds the one immutable {@link GroupPolicy} (ADR-021
 * sections 6.2 to 6.4; OpenSpec change {@code id-ms-group-authorization-phase-1-file-and-chart}).
 *
 * <p>Every refusal is an {@link InvalidGroupRulesException} (never a raw SnakeYAML exception, a
 * {@code ClassCastException}, a {@code StackOverflowError} or an {@code OutOfMemoryError}), raised
 * within bounded time and memory, whose message names the offending key or value and, inside a
 * group entry, the group id.
 *
 * <p>The work is in three steps so that each can be reasoned about alone: the size check, the safe
 * parse into plain data ({@link #parse}), and the checks of that data ({@link #toPolicy}). All
 * checks run on the parsed tree before anything is built from it, so an unknown key, a wrong shape
 * or a coercion a lenient binder would accept is refused whatever a binder would have done.
 */
public final class GroupRulesLoader {

  /** Largest accepted rules document, in bytes: the Kubernetes ConfigMap limit (1 MiB). */
  public static final int MAX_DOCUMENT_BYTES = 1_048_576;

  /** Largest accepted number of aliases of a collection. */
  public static final int MAX_ALIASES = 10;

  /** Largest accepted nesting depth of collections. */
  public static final int MAX_NESTING_DEPTH = 10;

  /** Largest accepted scalar, in characters. */
  public static final int MAX_SCALAR_LENGTH = 256;

  /** Largest accepted number of group entries (ADR-021 section 6.4). */
  public static final int MAX_GROUPS = 1000;

  /** Largest accepted number of keys in one list (ADR-021 section 6.4). */
  public static final int MAX_KEYS_PER_LIST = 1000;

  private static final List<String> TOP_LEVEL_KEYS =
      List.of("mode", "unconfiguredDefault", "groups");
  private static final List<String> GROUP_KEYS =
      List.of("roles", "specifications", "intents", "platform", "peerIdentities");

  // The ISO control characters (Character.isISOControl), the C1 range U+0080 to U+009F included.
  private static final Pattern CONTROL_CHARACTER = Pattern.compile("\\p{Cc}");

  private static final String WILDCARD = "*";
  private static final int MAX_QUOTED_LENGTH = 80;

  private GroupRulesLoader() {}

  /**
   * Reads the file at {@code rulesFile} (following symbolic links, as a Kubernetes ConfigMap mount
   * needs), reads no more than {@link #MAX_DOCUMENT_BYTES} plus one byte, and builds the policy
   * with {@link #load(byte[])}. An absent file, a directory or any other unreadable path is an
   * {@link InvalidGroupRulesException} whose message contains the path, with control characters
   * shown as {@code ?} and cut at {@link #MAX_SCALAR_LENGTH}, and names the I/O cause by its class
   * alone, because the message of that cause is the raw path.
   */
  public static GroupPolicy load(Path rulesFile) {
    byte[] fileBytes;
    try (InputStream in = Files.newInputStream(rulesFile)) {
      // One byte more than the bound is enough to tell an oversized file without reading all of it.
      fileBytes = in.readNBytes(MAX_DOCUMENT_BYTES + 1);
    } catch (IOException e) {
      throw new InvalidGroupRulesException(
          "The group rules file "
              + printable(rulesFile.toString(), MAX_SCALAR_LENGTH)
              + " cannot be read: "
              + e.getClass().getSimpleName());
    }
    return load(fileBytes);
  }

  /**
   * Checks the size ({@link #MAX_DOCUMENT_BYTES}, before any parsing), then {@link #parse}, then
   * {@link #toPolicy}, with the {@code sha256} of {@code fileBytes} as the policy version.
   */
  public static GroupPolicy load(byte[] fileBytes) {
    Map<String, Object> tree = parse(fileBytes);
    return toPolicy(tree, sha256Hex(fileBytes));
  }

  /**
   * The policy of an instance with no rules file: mode {@code off}, so nothing is checked. Its
   * version is the {@code sha256} of zero bytes, which no loadable file can have (an empty file is
   * refused), so it never reads as a real file's hash.
   */
  static GroupPolicy withoutRulesFile() {
    return new GroupPolicy(
        Mode.OFF, UnconfiguredDefault.COARSE_ONLY, sha256Hex(new byte[0]), Map.of());
  }

  /**
   * The safe parse and nothing else: builds only plain data (maps with {@code String} keys, lists,
   * strings, booleans, numbers), instantiates no application type and honours no YAML tag that
   * names a class; refuses an oversized document (message names {@link #MAX_DOCUMENT_BYTES}), more
   * than {@link #MAX_ALIASES} aliases, nesting deeper than {@link #MAX_NESTING_DEPTH}, a scalar
   * longer than {@link #MAX_SCALAR_LENGTH} (message names that bound), a repeated mapping key at
   * any level (message names the key), malformed YAML, and a root that is not a mapping. An empty
   * or comment-only document gives an empty map. It does not look at keys, roles, modes or groups:
   * that is {@link #toPolicy}.
   *
   * <p>The scalar {@code off} reaches {@link #toPolicy} as the text {@code off}: {@code mode: off}
   * and {@code mode: "off"} both mean {@code off}, while {@code mode: false} and {@code mode: no}
   * do not.
   */
  public static Map<String, Object> parse(byte[] fileBytes) {
    return RulesYamlParser.parse(fileBytes);
  }

  /**
   * Checks the parsed tree and builds the policy: shape of every key, unknown keys at every level
   * (case-sensitive), {@code mode} and {@code unconfiguredDefault} required and exact, group ids in
   * the header syntax in lower case, roles, key lists, the wildcard and platform rules (a platform
   * entry names its calling service by exactly one ServiceAccount name in {@code peerIdentities})
   * and the 1000 limits of ADR-021 sections 6.2 and 6.4. A lenient coercion (the string {@code
   * "true"} for a boolean, the string {@code "busops"} or {@code "a,b"} for a list) is a wrong
   * shape. The policy keeps no reference into {@code tree}.
   *
   * @param policyVersion becomes {@link GroupPolicy#policyVersion()}
   */
  public static GroupPolicy toPolicy(Map<String, Object> tree, String policyVersion) {
    rejectUnknownKeys(tree, TOP_LEVEL_KEYS, "The rules file");
    Mode mode = required(tree, "mode", Mode.class);
    UnconfiguredDefault unconfiguredDefault =
        required(tree, "unconfiguredDefault", UnconfiguredDefault.class);

    Map<String, GroupPolicy.Entry> entries = new LinkedHashMap<>();
    if (tree.containsKey("groups")) {
      if (!(tree.get("groups") instanceof Map<?, ?> groups)) {
        throw invalid(
            "groups must be a mapping of group id to entry, found " + describe(tree.get("groups")));
      }
      if (groups.size() > MAX_GROUPS) {
        throw invalid(
            "groups holds " + groups.size() + " entries, more than the limit of " + MAX_GROUPS);
      }
      for (Map.Entry<?, ?> group : groups.entrySet()) {
        GroupPolicy.Entry entry = entry(group.getKey(), group.getValue());
        entries.put(entry.groupId(), entry);
      }
    }
    return new GroupPolicy(mode, unconfiguredDefault, policyVersion, entries);
  }

  private static GroupPolicy.Entry entry(Object key, Object value) {
    // The header takes any case; the file holds the lower-case form only.
    if (!(key instanceof String groupId)
        || !GroupIdSyntax.isValid(groupId)
        || !groupId.equals(GroupIdSyntax.lowerCaseAscii(groupId))) {
      throw invalid(
          "group id "
              + describe(key)
              + " is not valid: it must be 2 to 128 lower-case letters, digits, '.', '_' or '-',"
              + " starting with a letter or digit");
    }
    String where = "group " + describe(groupId);
    if (!(value instanceof Map<?, ?> fields)) {
      throw invalid(where + " must be a mapping of roles and bindings, found " + describe(value));
    }
    rejectUnknownKeys(fields, GROUP_KEYS, where);

    Set<Role> roles = roles(where, fields);
    boolean platform = platform(where, fields);
    List<String> specifications = keyList(where, "specifications", fields);
    List<String> intents = keyList(where, "intents", fields);
    List<String> peerIdentities = keyList(where, "peerIdentities", fields);

    checkWildcard(where, "specifications", specifications, platform);
    checkWildcard(where, "intents", intents, platform);
    checkPlatformPeerIdentities(where, platform, peerIdentities);
    return new GroupPolicy.Entry(groupId, roles, specifications, intents, platform, peerIdentities);
  }

  /**
   * A platform entry names its calling service by exactly one ServiceAccount name, so a missing,
   * empty or longer list is refused. It runs after {@link #keyList}, which has already refused a
   * repeated, blank or oversized list with its own message. The names are not echoed: only their
   * number is, so the message holds no text of the file beyond the group id. An entry that is not a
   * platform entry is not checked here.
   */
  private static void checkPlatformPeerIdentities(
      String where, boolean platform, List<String> peerIdentities) {
    if (platform && peerIdentities.size() != 1) {
      throw invalid(
          where
              + " is a platform entry and its peerIdentities must list exactly one ServiceAccount"
              + " name, found "
              + (peerIdentities.isEmpty() ? "none" : String.valueOf(peerIdentities.size())));
    }
  }

  private static Set<Role> roles(String where, Map<?, ?> fields) {
    if (!fields.containsKey("roles")) {
      throw invalid(where + " has no roles: list at least one of " + spellings(Role.class));
    }
    if (!(fields.get("roles") instanceof List<?> items) || items.isEmpty()) {
      throw invalid(
          where
              + ": roles must be a list of at least one of "
              + spellings(Role.class)
              + ", found "
              + describe(fields.get("roles")));
    }
    Set<Role> roles = EnumSet.noneOf(Role.class);
    for (Object item : items) {
      roles.add(
          choice(Role.class, item)
              .orElseThrow(
                  () ->
                      invalid(
                          where
                              + ": unknown role "
                              + describe(item)
                              + ", the roles are "
                              + spellings(Role.class))));
    }
    return roles;
  }

  private static boolean platform(String where, Map<?, ?> fields) {
    if (!fields.containsKey("platform")) {
      return false;
    }
    if (fields.get("platform") instanceof Boolean flag) {
      return flag;
    }
    throw invalid(
        where + ": platform must be true or false, found " + describe(fields.get("platform")));
  }

  /** A list of non-empty, distinct text keys, at most {@link #MAX_KEYS_PER_LIST} of them. */
  private static List<String> keyList(String where, String name, Map<?, ?> fields) {
    if (!fields.containsKey(name)) {
      return List.of();
    }
    if (!(fields.get(name) instanceof List<?> items)) {
      throw invalid(
          where
              + ": "
              + name
              + " must be a list of text keys, found "
              + describe(fields.get(name)));
    }
    if (items.size() > MAX_KEYS_PER_LIST) {
      throw invalid(
          where
              + ": "
              + name
              + " holds "
              + items.size()
              + " keys, more than the limit of "
              + MAX_KEYS_PER_LIST);
    }
    List<String> keys = new ArrayList<>(items.size());
    Set<String> seen = new HashSet<>();
    for (Object item : items) {
      if (!(item instanceof String key)) {
        throw invalid(where + ": " + name + " must hold text keys only, found " + describe(item));
      }
      if (key.isBlank()) {
        throw invalid(where + ": " + name + " holds an empty key");
      }
      if (!seen.add(key)) {
        throw invalid(where + ": " + name + " repeats the key " + describe(key));
      }
      keys.add(key);
    }
    return keys;
  }

  /** The wildcard belongs to platform entries only, and then stands alone in its list. */
  private static void checkWildcard(
      String where, String name, List<String> keys, boolean platform) {
    if (!keys.contains(WILDCARD)) {
      return;
    }
    if (!platform) {
      throw invalid(where + ": " + name + " lists '*', which only a platform entry may use");
    }
    if (keys.size() > 1) {
      throw invalid(
          where + ": " + name + " lists '*' beside other keys; '*' must be the whole list");
    }
  }

  private static void rejectUnknownKeys(Map<?, ?> map, List<String> known, String where) {
    for (Object key : map.keySet()) {
      if (!(key instanceof String text) || !known.contains(text)) {
        throw invalid(where + " has an unknown key " + describe(key) + "; the keys are " + known);
      }
    }
  }

  /** A required key whose value is exactly one of the file spellings of {@code type}. */
  private static <E extends Enum<E>> E required(Map<?, ?> map, String key, Class<E> type) {
    if (!map.containsKey(key)) {
      throw invalid(key + " is required: one of " + spellings(type));
    }
    return choice(type, map.get(key))
        .orElseThrow(
            () ->
                invalid(
                    key
                        + " must be one of "
                        + spellings(type)
                        + ", found "
                        + describe(map.get(key))));
  }

  /** The constant whose file spelling is {@code value}; case-sensitive, text only. */
  private static <E extends Enum<E>> Optional<E> choice(Class<E> type, Object value) {
    if (value instanceof String text) {
      for (E constant : type.getEnumConstants()) {
        if (spelling(constant).equals(text)) {
          return Optional.of(constant);
        }
      }
    }
    return Optional.empty();
  }

  /** As written in the file: lower case, with a hyphen where the constant has an underscore. */
  private static String spelling(Enum<?> constant) {
    return constant.name().toLowerCase(Locale.ROOT).replace('_', '-');
  }

  private static <E extends Enum<E>> String spellings(Class<E> type) {
    List<String> names = new ArrayList<>();
    for (E constant : type.getEnumConstants()) {
      names.add(spelling(constant));
    }
    return String.join(", ", names);
  }

  /**
   * Names a value in a message without printing a structure: a scalar is shown (shortened), a
   * collection is only called one, so a self-referencing tree cannot recurse here.
   */
  private static String describe(Object value) {
    if (value == null) {
      return "null";
    }
    if (value instanceof Map<?, ?>) {
      return "a mapping";
    }
    if (value instanceof List<?>) {
      return "a list";
    }
    String text = printable(value.toString(), MAX_QUOTED_LENGTH);
    return value instanceof String ? "'" + text + "'" : text;
  }

  /**
   * File text as it may appear in a message: shortened, and with control characters replaced so a
   * value cannot spread a message over several log lines.
   */
  static String printable(String text, int maxLength) {
    String shortened = text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
    return CONTROL_CHARACTER.matcher(shortened).replaceAll("?");
  }

  private static InvalidGroupRulesException invalid(String message) {
    return new InvalidGroupRulesException(message);
  }

  static void requireWithinSizeBound(byte[] fileBytes) {
    if (fileBytes.length > MAX_DOCUMENT_BYTES) {
      throw invalid(
          "The group rules file is larger than the limit of " + MAX_DOCUMENT_BYTES + " bytes");
    }
  }

  static String sha256Hex(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required of every Java platform", e);
    }
  }
}
