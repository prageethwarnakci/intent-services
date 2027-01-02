package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

import com.intentplatform.intentdefinitionms.authorization.GroupRulesLoader;
import com.intentplatform.intentdefinitionms.authorization.InvalidGroupRulesException;
import com.intentplatform.intentdefinitionms.functional.support.GroupEnforceFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.GroupTestTokens;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * One definition of the group id syntax (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.2, 2.13 and 2.14; capability {@code
 * id-ms-group-context-filter}, requirement "The header contract and the routes outside the check";
 * ID MS specification 3.15 "Header contract"): 2 to 128 characters, {@code
 * ^[a-z0-9][a-z0-9._-]{1,127}$} after lower-casing. The rules loader (group ids in the file), the
 * group-context filter (the header) and the audit record (the stored group id) must accept and
 * refuse exactly the same values, which is only certain when they share one definition.
 *
 * <p>The table holds ASCII values only. A value that is valid after lower-casing is valid for the
 * header and the audit record as received; a rules file holds ids already in lower case, and the
 * loader still refuses an upper-case id as written (phase 1, "Group id: ... an upper-case entry
 * id"), so for a table value the loader is asked about its lower-case form and, separately, shown
 * to refuse an upper-case form as written. An empty header value is left out, because whether it
 * counts as absent or malformed is not stated.
 *
 * <p>The shared helper is named {@value #HELPER}, a public class with the public static method
 * {@code boolean isValid(String received)}: it lower-cases {@code received} (locale independent)
 * and applies the one expression; {@code null} is not valid. It is reached by reflection so this
 * class compiles before it exists. A last test scans the production sources and demands that the
 * expression is written once.
 */
class GroupIdSyntaxAgreementFunctionalTest extends GroupEnforceFunctionalTestBase {

  private static final String HELPER =
      "com.intentplatform.intentdefinitionms.authorization.GroupIdSyntax";
  private static final Pattern EXPECTED = Pattern.compile("[a-z0-9][a-z0-9._-]{1,127}");

  private static final String CALLER = "syntax-agreement-caller";

  /** Every value of the table with whether it is valid after lower-casing. */
  static Stream<Arguments> table() {
    return Stream.of(
        Arguments.of("two characters", "ab", true),
        Arguments.of("letter and digit", "a1", true),
        Arguments.of("a digit first", "0a", true),
        Arguments.of("an entry of the fixture", "g1", true),
        Arguments.of("dot underscore hyphen", "a.b_c-d", true),
        Arguments.of("upper case", "Mixed-Case", true),
        Arguments.of("128 characters", "a" + "b".repeat(127), true),
        Arguments.of("128 characters upper case", "A" + "B".repeat(127), true),
        Arguments.of("one character", "a", false),
        Arguments.of("129 characters", "a" + "b".repeat(128), false),
        Arguments.of("a leading dot", ".ab", false),
        Arguments.of("a leading hyphen", "-ab", false),
        Arguments.of("a leading underscore", "_ab", false),
        Arguments.of("a space inside", "g 1", false),
        Arguments.of("a comma", "g,1", false),
        Arguments.of("a slash", "g/1", false),
        Arguments.of("a colon", "g:1", false),
        Arguments.of("an at sign", "g@1", false),
        Arguments.of("a semicolon", "g;1", false),
        Arguments.of("an asterisk", "g*1", false),
        Arguments.of("an equals sign", "g=1", false),
        Arguments.of("a percent sign", "g%1", false));
  }

  @Test
  @DisplayName("Syntax table: the oracle of this table is the expression of the specification")
  void theTableAgreesWithTheExpressionOfTheSpecification() {
    table()
        .forEach(
            arguments -> {
              Object[] row = arguments.get();
              String value = (String) row[1];
              assertThat(EXPECTED.matcher(value.toLowerCase(Locale.ROOT)).matches())
                  .as("table row %s", row[0])
                  .isEqualTo(row[2]);
            });
  }

  // ---- the audit record
  // --------------------------------------------------------------------------

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("table")
  @DisplayName(
      "Syntax table: the audit record stores a valid value as received and a refused one as null")
  void theAuditRecordAgrees(String name, String value, boolean valid) {
    IdMsAuditRecord record =
        new IdMsAuditRecord("OP", "id", null, null, null, null, "corr", "caller", "SUCCESS", null);

    record.recordGroupDecision(
        value, List.of("busops"), List.of("busops"), null, "ALLOW", "group", "h");

    assertThat(record.getGroupId()).isEqualTo(valid ? value : null);
  }

  // ---- the rules loader
  // --------------------------------------------------------------------------

  private static byte[] fileWithGroup(String groupId) {
    String yaml =
        "mode: observe\nunconfiguredDefault: coarse-only\ngroups:\n  \""
            + groupId
            + "\":\n    roles: [busops]\n";
    return yaml.getBytes(StandardCharsets.UTF_8);
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("table")
  @DisplayName(
      "Syntax table: the rules loader accepts a valid id in lower case and refuses a refused one")
  void theRulesLoaderAgrees(String name, String value, boolean valid) {
    byte[] file = fileWithGroup(value.toLowerCase(Locale.ROOT));

    if (valid) {
      assertThat(GroupRulesLoader.load(file).resolve(value)).isPresent();
    } else {
      assertThatThrownBy(() -> GroupRulesLoader.load(file))
          .isInstanceOf(InvalidGroupRulesException.class);
    }
  }

  @Test
  @DisplayName("Syntax table: the rules loader still refuses an upper-case id as written")
  void theRulesLoaderRefusesAnUpperCaseIdAsWritten() {
    assertThatThrownBy(() -> GroupRulesLoader.load(fileWithGroup("Mixed-Case")))
        .isInstanceOf(InvalidGroupRulesException.class);
  }

  // ---- the filter
  // --------------------------------------------------------------------------------

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("table")
  @DisplayName(
      "Syntax table: the filter refuses a refused value as malformed and accepts a valid one")
  void theFilterAgrees(String name, String value, boolean valid) {
    Reply reply =
        list(Request.with(GroupTestTokens.withRoles(List.of("busops"), CALLER)).group(value));

    if (valid) {
      assertThat(reply.status()).as(reply.shortBody()).isEqualTo(200);
    } else {
      assertThat(reply.status()).isEqualTo(400);
      assertThat(json(reply).path("reason").asText()).isEqualTo("GROUP_HEADER_MALFORMED");
    }
  }

  // ---- the one shared definition
  // -----------------------------------------------------------------

  private static boolean helperAccepts(String value) {
    Class<?> helper;
    try {
      helper = Class.forName(HELPER);
    } catch (ClassNotFoundException e) {
      fail(
          "The shared helper "
              + HELPER
              + " does not exist yet: it must be created as a public class with the public static"
              + " method boolean isValid(String received) (task 2.2 of the change).");
      throw new IllegalStateException(e);
    }
    try {
      Method isValid = helper.getMethod("isValid", String.class);
      return (boolean) isValid.invoke(null, value);
    } catch (NoSuchMethodException e) {
      fail(HELPER + " has no public static method boolean isValid(String received).");
      throw new IllegalStateException(e);
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException(e);
    }
  }

  @ParameterizedTest(name = "{0} [{1}]")
  @MethodSource("table")
  @DisplayName("Syntax table: the shared helper gives the same answer as the three users")
  void theSharedHelperAgrees(String name, String value, boolean valid) {
    assertThat(helperAccepts(value)).isEqualTo(valid);
  }

  @Test
  @DisplayName("Syntax table: the shared helper refuses null")
  void theSharedHelperRefusesNull() {
    assertThat(helperAccepts(null)).isFalse();
  }

  /**
   * The tail of the group id expression: a character class and the quantifier {@code {1,127}}, the
   * length of a group id after its first character. The class is matched with its characters in any
   * order, so reordering them neither hides a second definition nor makes another pattern look like
   * one. The characters alone are not the mark: the correlation id pattern holds the same ones,
   * with the quantifier {@code {1,128}}.
   */
  private static final Pattern GROUP_ID_EXPRESSION_TAIL =
      Pattern.compile("\\[[^\\]]*\\]\\{1,127\\}");

  private static boolean writesTheGroupIdExpression(String source) {
    return GROUP_ID_EXPRESSION_TAIL.matcher(source).find();
  }

  static Stream<Arguments> sourceLines() {
    return Stream.of(
        Arguments.of(
            "the group id expression", "Pattern.compile(\"[a-z0-9][a-z0-9._-]{1,127}\");", true),
        Arguments.of(
            "the group id expression with its characters reordered",
            "Pattern.compile(\"[a-z0-9][a-z0-9_.-]{1,127}\");",
            true),
        Arguments.of(
            "the correlation id pattern as it was",
            "Pattern.compile(\"[A-Za-z0-9._-]{1,128}\");",
            false),
        Arguments.of(
            "the correlation id pattern with its characters reordered",
            "Pattern.compile(\"[A-Za-z0-9_.-]{1,128}\");",
            false));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sourceLines")
  @DisplayName(
      "Syntax table: the source scan finds the group id expression in any order of its characters")
  void theSourceScanFindsOnlyTheGroupIdExpression(String name, String line, boolean found) {
    assertThat(writesTheGroupIdExpression(line)).isEqualTo(found);
  }

  @Test
  @DisplayName(
      "Syntax table: the expression is written once in the production sources, in the helper")
  void theExpressionIsWrittenOnceInTheProductionSources() throws IOException {
    Path sources = Path.of("src/main/java");
    List<String> holders;
    try (Stream<Path> files = Files.walk(sources)) {
      holders =
          files
              .filter(path -> path.toString().endsWith(".java"))
              .filter(
                  path -> {
                    try {
                      return writesTheGroupIdExpression(Files.readString(path));
                    } catch (IOException e) {
                      throw new UncheckedIOException(e);
                    }
                  })
              .map(path -> path.getFileName().toString())
              .sorted()
              .toList();
    }

    assertThat(holders)
        .as("the production source files that write the group id character class")
        .containsExactly("GroupIdSyntax.java");
  }
}
