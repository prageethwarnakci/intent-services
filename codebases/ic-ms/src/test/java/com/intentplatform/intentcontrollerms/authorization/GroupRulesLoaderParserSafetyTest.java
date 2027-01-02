package com.intentplatform.intentcontrollerms.authorization;

import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.OFF_FILE;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithGroup;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.fileWithPlatformEntry;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.header;
import static com.intentplatform.intentcontrollerms.authorization.GroupRulesFixtures.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.intentplatform.intentcontrollerms.authorization.GroupPolicy.Mode;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Parser-safety tests for the rules loader (OpenSpec change {@code
 * ic-ms-group-authorization-build}, task 2.1; capability {@code ic-ms-group-rules-file}, which
 * follows the ID MS loader). The rules file arrives in a ConfigMap, so it is untrusted input to
 * start-up: every hostile or malformed file must end in an {@link InvalidGroupRulesException}
 * within a bounded time and a bounded allocation, never in a hang, an out-of-memory error, a stack
 * overflow or an instance of an application type.
 *
 * <p>Inputs are sized from the loader's published bounds, so the developer may change a bound's
 * value; the tests follow. A refusal is proved to be caused by the bound under test by feeding it
 * an otherwise valid file (aliases, scalars, size) or by calling {@link GroupRulesLoader#parse}
 * alone (nesting depth, repeated keys), which checks nothing but the safe parse.
 */
class GroupRulesLoaderParserSafetyTest {

  private static final Duration TIME_BUDGET = Duration.ofSeconds(10);
  private static final long ALLOCATION_BUDGET_BYTES = 48L * 1024 * 1024;

  // ---- helpers ---------------------------------------------------------------------------------

  /**
   * Runs {@code call}, which must be refused with an {@link InvalidGroupRulesException} within
   * {@link #TIME_BUDGET} and without allocating more than {@link #ALLOCATION_BUDGET_BYTES} on the
   * calling thread, and returns the refusal.
   */
  private static InvalidGroupRulesException refusedWithinBounds(Runnable call) {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    AtomicLong allocated = new AtomicLong(-1);
    assertTimeoutPreemptively(
        TIME_BUDGET,
        () -> {
          com.sun.management.ThreadMXBean threads =
              (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
          long thread = Thread.currentThread().threadId();
          long before = threads.getThreadAllocatedBytes(thread);
          try {
            call.run();
          } catch (Throwable failure) {
            thrown.set(failure);
          }
          long after = threads.getThreadAllocatedBytes(thread);
          allocated.set(before < 0 || after < 0 ? -1 : after - before);
        });
    assertThat(thrown.get())
        .as("the loader must refuse with an InvalidGroupRulesException, not fail some other way")
        .isInstanceOf(InvalidGroupRulesException.class);
    if (allocated.get() >= 0) {
      assertThat(allocated.get())
          .as("bytes allocated while refusing")
          .isLessThan(ALLOCATION_BUDGET_BYTES);
    }
    return (InvalidGroupRulesException) thrown.get();
  }

  private static InvalidGroupRulesException loadRefused(byte[] file) {
    return refusedWithinBounds(() -> GroupRulesLoader.load(file));
  }

  private static InvalidGroupRulesException loadRefused(String yaml) {
    return loadRefused(utf8(yaml));
  }

  private static byte[] documentOfExactly(int size) {
    byte[] prefix = utf8(OFF_FILE + "#");
    byte[] document = new byte[size];
    System.arraycopy(prefix, 0, document, 0, prefix.length);
    Arrays.fill(document, prefix.length, size - 1, (byte) 'x');
    document[size - 1] = '\n';
    return document;
  }

  // ---- an empty or comment-only file -----------------------------------------------------------

  static Stream<Arguments> documentsWithNoContent() {
    return Stream.of(
        Arguments.of("empty", ""),
        Arguments.of("one newline", "\n"),
        Arguments.of("only spaces and blank lines", "   \n\n  \n"),
        Arguments.of("one comment", "# only a comment\n"),
        Arguments.of("several comments and blank lines", "# one\n\n# two\n   # three\n\n"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("documentsWithNoContent")
  @DisplayName("Parser safety: an empty or comment-only file is refused naming the missing mode")
  void anEmptyOrCommentOnlyFileIsRefusedNamingMode(String name, String content) {
    assertThat(loadRefused(content)).hasMessageContaining("mode");
  }

  @Test
  @DisplayName("Parser safety: comments and blank lines around real content are fine")
  void commentsAroundRealContentAreFine() {
    GroupPolicy policy = GroupRulesLoader.load(utf8("# header\n\n" + OFF_FILE + "\n# trailer\n"));

    assertThat(policy.mode()).isEqualTo(Mode.OFF);
  }

  @Test
  @DisplayName("Parser safety: the safe parse of an empty document is an empty tree")
  void theSafeParseOfAnEmptyDocumentIsAnEmptyTree() {
    assertThat(GroupRulesLoader.parse(utf8(""))).isEmpty();
    assertThat(GroupRulesLoader.parse(utf8("# nothing\n"))).isEmpty();
  }

  // ---- a repeated mapping key ------------------------------------------------------------------

  static Stream<Arguments> repeatedKeys() {
    String h = header("observe", "coarse-only");
    return Stream.of(
        Arguments.of(
            "repeated group id",
            h + "groups:\n  g1:\n    roles: [busops]\n  g1:\n    roles: [devops]\n",
            "g1"),
        Arguments.of(
            "repeated group id in a flow mapping",
            h + "groups: {g1: {roles: [busops]}, g1: {roles: [devops]}}\n",
            "g1"),
        Arguments.of(
            "repeated roles key", fileWithGroup("g1", "roles: [busops]\nroles: [devops]"), "roles"),
        Arguments.of(
            "repeated specifications key",
            fileWithGroup("g1", "roles: [busops]\nspecifications: [a]\nspecifications: [b]"),
            "specifications"),
        Arguments.of(
            "repeated mode, the later one invalid",
            "mode: off\nmode: bogus\nunconfiguredDefault: coarse-only\n",
            "mode"),
        Arguments.of(
            "repeated mode, the later one valid",
            "mode: bogus\nmode: off\nunconfiguredDefault: coarse-only\n",
            "mode"),
        Arguments.of(
            "repeated mode, both valid and different",
            "mode: off\nmode: enforce\nunconfiguredDefault: coarse-only\n",
            "mode"),
        Arguments.of(
            "repeated unconfiguredDefault",
            "mode: off\nunconfiguredDefault: coarse-only\nunconfiguredDefault: deny\n",
            "unconfiguredDefault"),
        Arguments.of(
            "repeated groups key",
            h + "groups: {}\ngroups:\n  g1:\n    roles: [busops]\n",
            "groups"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("repeatedKeys")
  @DisplayName("Parser safety: a repeated key is refused naming it; the later value never wins")
  void aRepeatedKeyIsRefusedAndTheLaterValueNeverWins(String name, String yaml, String key) {
    assertThat(loadRefused(yaml)).hasMessageContaining(key);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("repeatedKeys")
  @DisplayName("Parser safety: a repeated key is already refused by the safe parse, before binding")
  void aRepeatedKeyIsRefusedByTheSafeParseBeforeBinding(String name, String yaml, String key) {
    assertThat(refusedWithinBounds(() -> GroupRulesLoader.parse(utf8(yaml))))
        .hasMessageContaining(key);
  }

  // ---- aliases beyond the bound ----------------------------------------------------------------

  /** An otherwise valid file whose groups share one roles list through {@code aliases} aliases. */
  private static String fileWithAliases(int aliases) {
    StringBuilder file =
        new StringBuilder(header("observe", "coarse-only"))
            .append("groups:\n  g0:\n    roles: &shared [busops]\n");
    for (int i = 1; i <= aliases; i++) {
      file.append("  g").append(i).append(":\n    roles: *shared\n");
    }
    return file.toString();
  }

  @Test
  @DisplayName("Parser safety: a file with fewer aliases than the bound loads")
  void aFileWithFewerAliasesThanTheBoundLoads() {
    GroupPolicy policy =
        GroupRulesLoader.load(utf8(fileWithAliases(GroupRulesLoader.MAX_ALIASES - 1)));

    assertThat(policy.resolve("g0")).isPresent();
    assertThat(policy.resolve("g" + (GroupRulesLoader.MAX_ALIASES - 1))).isPresent();
  }

  @Test
  @DisplayName("Parser safety: an otherwise valid file with more aliases than the bound is refused")
  void anOtherwiseValidFileWithMoreAliasesThanTheBoundIsRefused() {
    loadRefused(fileWithAliases(GroupRulesLoader.MAX_ALIASES + 1));
  }

  @Test
  @DisplayName("Parser safety: an alias expansion bomb is refused by the safe parse, quickly")
  void anAliasExpansionBombIsRefusedByTheSafeParse() {
    // Nine levels of nine references: about 3.4 billion elements if expanded, 81 aliases to write.
    StringBuilder bomb = new StringBuilder("a0: &a0 [x, x, x, x, x, x, x, x, x]\n");
    for (int level = 1; level <= 9; level++) {
      bomb.append("a").append(level).append(": &a").append(level).append(" [");
      bomb.append(String.join(", ", Collections.nCopies(9, "*a" + (level - 1))));
      bomb.append("]\n");
    }

    refusedWithinBounds(() -> GroupRulesLoader.parse(utf8(bomb.toString())));
  }

  // ---- nesting beyond the bound ----------------------------------------------------------------

  private static String nestedFlow(int depth) {
    return "a: " + "[".repeat(depth) + "1" + "]".repeat(depth) + "\n";
  }

  private static String nestedBlock(int depth) {
    StringBuilder yaml = new StringBuilder();
    for (int level = 0; level < depth; level++) {
      yaml.append(" ".repeat(level)).append("k").append(level).append(":\n");
    }
    yaml.append(" ".repeat(depth)).append("leaf: 1\n");
    return yaml.toString();
  }

  @Test
  @DisplayName("Parser safety: nesting within the bound is parsed")
  void nestingWithinTheBoundIsParsed() {
    Map<String, Object> tree =
        GroupRulesLoader.parse(utf8(nestedFlow(GroupRulesLoader.MAX_NESTING_DEPTH - 3)));

    assertThat(tree).containsKey("a");
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"flow", "block"})
  @DisplayName("Parser safety: nesting beyond the bound is refused by the safe parse")
  void nestingBeyondTheBoundIsRefused(String style) {
    int depth = GroupRulesLoader.MAX_NESTING_DEPTH + 2;
    String yaml = style.equals("flow") ? nestedFlow(depth) : nestedBlock(depth);

    refusedWithinBounds(() -> GroupRulesLoader.parse(utf8(yaml)));
  }

  @Test
  @DisplayName("Parser safety: a hundred thousand levels end in a refusal, not a stack overflow")
  void aHundredThousandLevelsEndInARefusalNotAStackOverflow() {
    byte[] hostile = utf8(nestedFlow(100_000));

    refusedWithinBounds(() -> GroupRulesLoader.parse(hostile));
    loadRefused(hostile);
  }

  // ---- an oversized document -------------------------------------------------------------------

  @Test
  @DisplayName("Parser safety: a document of exactly the size bound loads")
  void aDocumentOfExactlyTheSizeBoundLoads() {
    byte[] document = documentOfExactly(GroupRulesLoader.MAX_DOCUMENT_BYTES);

    assertThat(GroupRulesLoader.load(document).mode()).isEqualTo(Mode.OFF);
  }

  @Test
  @DisplayName("Parser safety: a document one byte over the size bound is refused naming the bound")
  void aDocumentOneByteOverTheSizeBoundIsRefusedNamingTheBound() {
    byte[] document = documentOfExactly(GroupRulesLoader.MAX_DOCUMENT_BYTES + 1);

    assertThat(loadRefused(document))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_DOCUMENT_BYTES));
  }

  @Test
  @DisplayName(
      "Parser safety: the size is checked before parsing, so unparsable bulk still names it")
  void theSizeIsCheckedBeforeParsing() {
    // If this were parsed first, the refusal would be about nesting or syntax, not the size bound.
    byte[] bulk = new byte[8 * GroupRulesLoader.MAX_DOCUMENT_BYTES];
    Arrays.fill(bulk, (byte) '{');

    assertThat(loadRefused(bulk))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_DOCUMENT_BYTES));
    assertThat(refusedWithinBounds(() -> GroupRulesLoader.parse(bulk)))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_DOCUMENT_BYTES));
  }

  @Test
  @DisplayName("Parser safety: an oversized file on disk is refused without being read in full")
  void anOversizedFileOnDiskIsRefusedWithoutBeingReadInFull(@TempDir Path directory)
      throws IOException {
    Path file = directory.resolve("rules.yaml");
    try (RandomAccessFile sparse = new RandomAccessFile(file.toFile(), "rw")) {
      sparse.setLength(96L * 1024 * 1024);
    }

    assertThat(refusedWithinBounds(() -> GroupRulesLoader.load(file)))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_DOCUMENT_BYTES));
  }

  // ---- an oversized scalar ---------------------------------------------------------------------

  @ParameterizedTest(name = "list {0}")
  @ValueSource(strings = {"specifications", "intents"})
  @DisplayName("Parser safety: a scalar of exactly the scalar bound loads")
  void aScalarOfExactlyTheScalarBoundLoads(String list) {
    String key = "k".repeat(GroupRulesLoader.MAX_SCALAR_LENGTH);

    GroupPolicy policy =
        GroupRulesLoader.load(
            utf8(fileWithGroup("g1", "roles: [busops]\n" + list + ": [" + key + "]")));

    GroupPolicy.Entry entry = policy.resolve("g1").orElseThrow();
    assertThat(list.equals("specifications") ? entry.specifications() : entry.intents())
        .containsExactly(key);
  }

  @ParameterizedTest(name = "list {0}")
  @ValueSource(strings = {"specifications", "intents"})
  @DisplayName("Parser safety: a scalar one character over the bound is refused naming the bound")
  void aScalarOneCharacterOverTheBoundIsRefusedNamingTheBound(String list) {
    String key = "k".repeat(GroupRulesLoader.MAX_SCALAR_LENGTH + 1);

    assertThat(loadRefused(fileWithGroup("g1", "roles: [busops]\n" + list + ": [" + key + "]")))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_SCALAR_LENGTH));
  }

  @Test
  @DisplayName("Parser safety: a peer identity over the scalar bound is refused naming the bound")
  void aPeerIdentityOverTheScalarBoundIsRefusedNamingTheBound() {
    String identity = "x".repeat(GroupRulesLoader.MAX_SCALAR_LENGTH + 1);
    String yaml = fileWithPlatformEntry("[" + identity + "]");

    assertThat(loadRefused(utf8(yaml)))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_SCALAR_LENGTH));
  }

  @Test
  @DisplayName("Parser safety: a scalar far over the scalar bound is refused naming that bound")
  void aScalarFarOverTheScalarBoundIsRefusedNamingThatBound() {
    // Inside the document bound, far over the scalar bound. 64 KiB, not the whole document: the
    // YAML reader copies its window once per 1 KiB chunk while one token is open, so one scalar of
    // about 1 MiB costs about 2 GB of allocation churn before any check of the loader can run, and
    // this test measures the loader's own work.
    String key = "k".repeat(64 * 1024);
    byte[] document = utf8(fileWithGroup("g1", "roles: [busops]\nspecifications: [" + key + "]"));
    assertThat(document.length).isLessThanOrEqualTo(GroupRulesLoader.MAX_DOCUMENT_BYTES);

    assertThat(loadRefused(document))
        .hasMessageContaining(String.valueOf(GroupRulesLoader.MAX_SCALAR_LENGTH));
    refusedWithinBounds(() -> GroupRulesLoader.parse(document));
  }

  // ---- wrong shapes, extra keys ----------------------------------------------------------------

  static Stream<Arguments> wrongShapes() {
    String h = header("observe", "coarse-only");
    Stream.Builder<Arguments> cases = Stream.builder();

    cases.add(shape("groups as a list", h + "groups:\n  - g1\n  - g2\n", "groups"));
    cases.add(shape("groups as a string", h + "groups: text\n", "groups"));
    cases.add(shape("groups as a number", h + "groups: 5\n", "groups"));
    cases.add(shape("group entry as a string", fileWithGroup("g1", "busops"), "g1"));
    cases.add(shape("group entry as a list", fileWithGroup("g1", "- busops"), "g1"));
    cases.add(shape("group entry as null", h + "groups:\n  g1:\n", "g1"));

    cases.add(shape("roles as a string", fileWithGroup("g1", "roles: busops"), "g1", "roles"));
    cases.add(
        shape(
            "roles as a comma-separated string",
            fileWithGroup("g1", "roles: \"busops,devops\""),
            "g1",
            "roles"));
    cases.add(shape("roles as null", fileWithGroup("g1", "roles:"), "g1", "roles"));
    cases.add(shape("roles as a number", fileWithGroup("g1", "roles: 5"), "g1", "roles"));
    cases.add(shape("a number in roles", fileWithGroup("g1", "roles: [1]"), "g1", "roles"));
    cases.add(shape("a map in roles", fileWithGroup("g1", "roles: [{a: b}]"), "g1", "roles"));
    cases.add(shape("a list in roles", fileWithGroup("g1", "roles: [[busops]]"), "g1", "roles"));
    cases.add(shape("a boolean in roles", fileWithGroup("g1", "roles: [true]"), "g1", "roles"));

    for (String list : List.of("specifications", "intents")) {
      String base = "roles: [busops]\n" + list + ": ";
      cases.add(shape("a number in " + list, fileWithGroup("g1", base + "[1]"), "g1", list));
      cases.add(shape("a decimal in " + list, fileWithGroup("g1", base + "[1.5]"), "g1", list));
      cases.add(shape("a map in " + list, fileWithGroup("g1", base + "[{a: b}]"), "g1", list));
      cases.add(shape("a list in " + list, fileWithGroup("g1", base + "[[a]]"), "g1", list));
      cases.add(shape("a boolean in " + list, fileWithGroup("g1", base + "[true]"), "g1", list));
      cases.add(shape(list + " as a string", fileWithGroup("g1", base + "a-string"), "g1", list));
      cases.add(
          shape(
              list + " as a comma-separated string",
              fileWithGroup("g1", base + "\"a,b\""),
              "g1",
              list));
      cases.add(shape(list + " as a number", fileWithGroup("g1", base + "5"), "g1", list));
      cases.add(shape(list + " as a map", fileWithGroup("g1", base + "{a: b}"), "g1", list));
    }

    for (String value : List.of("\"true\"", "1", "[true]", "maybe")) {
      cases.add(
          shape(
              "platform as " + value,
              fileWithGroup("g1", "platform: " + value + "\nroles: [devops]"),
              "g1",
              "platform"));
    }
    cases.add(
        shape(
            "peerIdentities as a string",
            fileWithPlatformEntry("ic-ms"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        shape(
            "a number in peerIdentities",
            fileWithPlatformEntry("[1]"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        shape(
            "a map in peerIdentities",
            fileWithPlatformEntry("[{a: b}]"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        shape(
            "a list in peerIdentities",
            fileWithPlatformEntry("[[ic-ms]]"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        shape(
            "peerIdentities as a map",
            fileWithPlatformEntry("{a: b}"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        shape(
            "peerIdentities as a number",
            fileWithPlatformEntry("5"),
            "mesh-lookup",
            "peerIdentities"));
    cases.add(
        shape(
            "a boolean in peerIdentities",
            fileWithPlatformEntry("[true]"),
            "mesh-lookup",
            "peerIdentities"));

    cases.add(shape("a list at the top level", "- mode\n- unconfiguredDefault\n"));
    cases.add(shape("a string at the top level", "just text\n"));
    cases.add(shape("a number at the top level", "42\n"));
    cases.add(shape("mode as a list", "mode: [off]\nunconfiguredDefault: coarse-only\n", "mode"));
    cases.add(shape("mode as a map", "mode: {a: b}\nunconfiguredDefault: coarse-only\n", "mode"));
    cases.add(
        shape(
            "unconfiguredDefault as a list",
            "mode: off\nunconfiguredDefault: [deny]\n",
            "unconfiguredDefault"));

    // an extra key beside a known one, and a key that differs by case only
    cases.add(shape("extra top-level key beside the known ones", h + "extra: x\n", "extra"));
    cases.add(shape("top-level Mode beside mode", h + "Mode: off\n", "Mode"));
    cases.add(
        shape(
            "extra group key beside roles",
            fileWithGroup("g1", "roles: [busops]\nextra: x"),
            "g1",
            "extra"));
    cases.add(
        shape(
            "group Intents beside intents",
            fileWithGroup("g1", "roles: [busops]\nintents: [a]\nIntents: [b]"),
            "g1",
            "Intents"));
    cases.add(
        shape(
            "group PeerIdentities beside peerIdentities",
            fileWithGroup("g1", "roles: [busops]\nPeerIdentities: [x]"),
            "g1",
            "PeerIdentities"));
    return cases.build();
  }

  private static Arguments shape(String name, String yaml, String... fragments) {
    return Arguments.of(name, yaml, List.of(fragments));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("wrongShapes")
  @DisplayName("Parser safety: a wrong shape or an extra key is refused naming the key")
  void aWrongShapeOrAnExtraKeyIsRefusedNamingTheKey(
      String name, String yaml, List<String> fragments) {
    InvalidGroupRulesException refusal = loadRefused(utf8(yaml));

    fragments.forEach(fragment -> assertThat(refusal.getMessage()).contains(fragment));
  }

  // ---- the safe parse builds only plain data ---------------------------------------------------

  @Test
  @DisplayName("Parser safety: the safe parse builds only maps, lists and scalars")
  void theSafeParseBuildsOnlyPlainData() {
    Map<String, Object> tree = GroupRulesLoader.parse(utf8(GroupRulesFixtures.ADR_SAMPLE));

    assertThat(tree).containsKeys("mode", "unconfiguredDefault", "groups");
    assertThat(tree.get("mode")).isEqualTo("enforce");
    assertOnlyPlainData(tree);
  }

  @Test
  @DisplayName("Parser safety: the text off reaches the checks as text, not as a YAML boolean")
  void theTextOffReachesTheChecksAsText() {
    assertThat(GroupRulesLoader.parse(utf8(OFF_FILE)).get("mode")).isEqualTo("off");
    assertThat(GroupRulesLoader.parse(utf8("mode: \"off\"\n")).get("mode")).isEqualTo("off");
  }

  private static void assertOnlyPlainData(Object node) {
    if (node instanceof Map<?, ?> map) {
      map.forEach(
          (key, value) -> {
            assertThat(key).isInstanceOf(String.class);
            assertOnlyPlainData(value);
          });
    } else if (node instanceof List<?> list) {
      list.forEach(GroupRulesLoaderParserSafetyTest::assertOnlyPlainData);
    } else if (node != null) {
      assertThat(node).isInstanceOfAny(String.class, Boolean.class, Number.class);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tagsThatNameAClass")
  @DisplayName("Parser safety: a YAML tag naming a class instantiates nothing and is refused")
  void aTagNamingAClassInstantiatesNothingAndIsRefused(String name, String yaml) {
    GroupRulesTripwire.INSTANCES.set(0);

    loadRefused(yaml);
    refusedWithinBounds(() -> GroupRulesLoader.parse(utf8(yaml)));

    assertThat(GroupRulesTripwire.INSTANCES.get())
        .as("instances of an application type built from the file")
        .isZero();
  }

  static Stream<Arguments> tagsThatNameAClass() {
    String tag = "!!" + GroupRulesTripwire.class.getName();
    return Stream.of(
        Arguments.of("as the value of mode", "mode: " + tag + " {}\nunconfiguredDefault: deny\n"),
        Arguments.of(
            "as a list item",
            fileWithGroup("g1", "roles: [busops]\nspecifications: [" + tag + " {}]")),
        Arguments.of(
            "as the whole group entry", header("off", "deny") + "groups:\n  g1: " + tag + " {}\n"),
        Arguments.of("as the root", tag + " {}\n"));
  }

  // ---- malformed documents ---------------------------------------------------------------------

  static Stream<Arguments> malformedDocuments() {
    return Stream.of(
        Arguments.of("an unclosed flow list", utf8("mode: [off\nunconfiguredDefault: deny\n")),
        Arguments.of("a tab as indentation", utf8("groups:\n\tg1:\n\t\troles: [busops]\n")),
        Arguments.of("a mapping value in a bad place", utf8("mode: off: on\n")),
        Arguments.of("an undefined alias", utf8("mode: *nothing\nunconfiguredDefault: deny\n")),
        Arguments.of("control characters", new byte[] {0x00, 0x01, 0x02, 0x03, 0x07}));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedDocuments")
  @DisplayName("Parser safety: a malformed document is refused as an invalid rules file")
  void aMalformedDocumentIsRefusedAsAnInvalidRulesFile(String name, byte[] document) {
    loadRefused(document);
  }

  // ---- unknown keys and repeated groups are checked on the parsed tree, before binding ----------

  private static Map<String, Object> tree(Object... keysAndValues) {
    Map<String, Object> tree = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      tree.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return tree;
  }

  private static Map<String, Object> validTree() {
    return tree(
        "mode",
        "observe",
        "unconfiguredDefault",
        "deny",
        "groups",
        tree(
            "g1",
            tree(
                "roles",
                new ArrayList<>(List.of("busops")),
                "specifications",
                new ArrayList<>(List.of("a", "b")))));
  }

  private static Map<String, Object> withGroup(Map<String, Object> groupEntry) {
    Map<String, Object> tree = validTree();
    @SuppressWarnings("unchecked")
    Map<String, Object> groups = (Map<String, Object>) tree.get("groups");
    groups.put("g1", groupEntry);
    return tree;
  }

  @Test
  @DisplayName("Tree checks: a valid parsed tree builds a policy that carries the given version")
  void aValidParsedTreeBuildsAPolicyCarryingTheGivenVersion() {
    GroupPolicy policy = GroupRulesLoader.toPolicy(validTree(), "version-under-test");

    assertThat(policy.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(policy.unconfiguredDefault()).isEqualTo(GroupPolicy.UnconfiguredDefault.DENY);
    assertThat(policy.policyVersion()).isEqualTo("version-under-test");
    assertThat(policy.resolve("g1").orElseThrow().specifications()).containsExactly("a", "b");
  }

  @Test
  @DisplayName("Tree checks: the policy keeps no reference into the tree it was built from")
  void thePolicyKeepsNoReferenceIntoTheTree() {
    Map<String, Object> tree = validTree();
    GroupPolicy policy = GroupRulesLoader.toPolicy(tree, "v");

    @SuppressWarnings("unchecked")
    Map<String, Object> entry =
        (Map<String, Object>) ((Map<String, Object>) tree.get("groups")).get("g1");
    @SuppressWarnings("unchecked")
    List<Object> specifications = (List<Object>) entry.get("specifications");
    specifications.add("added-after-the-build");
    tree.put("mode", "enforce");

    assertThat(policy.mode()).isEqualTo(Mode.OBSERVE);
    assertThat(policy.resolve("g1").orElseThrow().specifications()).containsExactly("a", "b");
  }

  @Test
  @DisplayName("Tree checks: an unknown top-level key is refused on the tree")
  void anUnknownTopLevelKeyIsRefusedOnTheTree() {
    Map<String, Object> tree = validTree();
    tree.put("unexpected", "x");

    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(tree, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("unexpected");
  }

  @Test
  @DisplayName("Tree checks: an unknown key in a group entry is refused on the tree")
  void anUnknownKeyInAGroupEntryIsRefusedOnTheTree() {
    Map<String, Object> tree = withGroup(tree("roles", List.of("busops"), "owner", "team-a"));

    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(tree, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("g1")
        .hasMessageContaining("owner");
  }

  @Test
  @DisplayName("Tree checks: a key differing from a known key only by case is refused on the tree")
  void aKeyDifferingFromAKnownKeyOnlyByCaseIsRefusedOnTheTree() {
    Map<String, Object> top = validTree();
    top.put("Groups", tree());
    Map<String, Object> entry =
        withGroup(tree("roles", List.of("busops"), "Intents", List.of("a")));

    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(top, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("Groups");
    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(entry, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("Intents");
  }

  @Test
  @DisplayName("Tree checks: two group ids that differ only by case are never merged")
  void twoGroupIdsDifferingOnlyByCaseAreNeverMerged() {
    Map<String, Object> tree = validTree();
    @SuppressWarnings("unchecked")
    Map<String, Object> groups = (Map<String, Object>) tree.get("groups");
    groups.put("G1", tree("roles", List.of("devops")));

    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(tree, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("G1");
  }

  static Stream<Arguments> coercionsALenientBinderWouldAccept() {
    return Stream.of(
        Arguments.of("roles as a string", tree("roles", "busops")),
        Arguments.of("roles as a comma-separated string", tree("roles", "busops,devops")),
        Arguments.of(
            "platform as the string true", tree("roles", List.of("busops"), "platform", "true")),
        Arguments.of(
            "specifications as a comma-separated string",
            tree("roles", List.of("busops"), "specifications", "a,b")),
        Arguments.of("intents as a string", tree("roles", List.of("busops"), "intents", "a")),
        Arguments.of(
            "peerIdentities as a string",
            tree("roles", List.of("devops"), "platform", true, "peerIdentities", "ic-ms")),
        Arguments.of(
            "a number in specifications",
            tree("roles", List.of("busops"), "specifications", List.of(1))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("coercionsALenientBinderWouldAccept")
  @DisplayName("Tree checks: a coercion a lenient binder would accept is a wrong shape on the tree")
  void aCoercionALenientBinderWouldAcceptIsAWrongShapeOnTheTree(
      String name, Map<String, Object> groupEntry) {
    Map<String, Object> tree = withGroup(groupEntry);

    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(tree, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("g1");
  }

  @Test
  @DisplayName("Tree checks: a boolean where mode is expected is refused naming mode")
  void aBooleanWhereModeIsExpectedIsRefusedNamingMode() {
    Map<String, Object> tree = validTree();
    tree.put("mode", Boolean.FALSE);

    assertThatThrownBy(() -> GroupRulesLoader.toPolicy(tree, "v"))
        .isInstanceOf(InvalidGroupRulesException.class)
        .hasMessageContaining("mode");
  }

  @Test
  @DisplayName("Tree checks: a tree with no groups key is a policy with no groups")
  void aMissingGroupsKeyIsAnEmptyPolicy() {
    GroupPolicy policy =
        GroupRulesLoader.toPolicy(tree("mode", "off", "unconfiguredDefault", "coarse-only"), "v");

    assertThat(policy.mode()).isEqualTo(Mode.OFF);
    assertThat(policy.resolve("g1")).isEmpty();
  }
}
