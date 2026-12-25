package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.jdbc.DatabaseDriver;

/**
 * The PostgreSQL-only migration of the group list cost fix (OpenSpec change {@code
 * id-ms-group-list-cost}, task 2.1; design D-H; capability {@code id-ms-group-list-cost},
 * requirement "The schema additions are expand-only").
 *
 * <p>The migration holds the two indexes and the statistics target that the list statements need.
 * It lives in {@code db/postgresql}, beside {@code db/migration}, because the tests run on H2 and
 * the indexes use {@code text_pattern_ops}, which only PostgreSQL has; Spring Boot replaces {@code
 * {vendor}} in {@code spring.flyway.locations} with the id of the connected database. Two things
 * are read from the source tree, not from the test classpath: the main {@code application.yml},
 * because {@code src/test/resources/application.yml} shadows it there, and the shared migrations,
 * so the version of the new file is checked against the files a developer can see.
 *
 * <p>What the script may hold is checked by {@link Script}, which is part of this class so that it
 * can be tried on scripts that are not the production file: a check that no script can fail proves
 * nothing, so each rule has a case that must be refused. The tests on the real file are the ones
 * that are red before the migration is written; the tests on {@link Script} itself pass before.
 */
class GroupListMigrationTest {

  private static final String MIGRATION_FILE = "V15__add_group_list_indexes.sql";
  private static final int MIGRATION_VERSION = 15;
  private static final String SHARED_CLASSPATH_DIRECTORY = "db/migration";
  private static final String POSTGRESQL_CLASSPATH_DIRECTORY = "db/postgresql";

  private static final Path SHARED_DIRECTORY =
      Path.of(MainFlywayLocations.MAIN_RESOURCES, SHARED_CLASSPATH_DIRECTORY);
  private static final Path POSTGRESQL_DIRECTORY =
      Path.of(MainFlywayLocations.MAIN_RESOURCES, POSTGRESQL_CLASSPATH_DIRECTORY);

  private static final Pattern VERSIONED_FILE = Pattern.compile("V(\\d+)__.+\\.sql");

  /** The script as design D-H states it. */
  static final String DESIGN_SCRIPT =
      """
      create index if not exists idx_intent_specification_created_at on intent_specification (created_at);
      create index if not exists idx_intent_specification_spec_key_bytes on intent_specification (spec_key text_pattern_ops);
      alter table intent_specification alter column spec_key set statistics 10;
      analyze intent_specification;
      """;

  // ---- the file and its place ------------------------------------------------------------------

  @Test
  @DisplayName(
      "Migration: the file is on the main classpath at db/postgresql and in that source folder")
  void theFileIsAtTheVendorLocation() {
    URL onClasspath = resource(POSTGRESQL_CLASSPATH_DIRECTORY + "/" + MIGRATION_FILE);

    assertThat(onClasspath)
        .as(
            "%s/%s on the main classpath (design D-H: a PostgreSQL-only migration)",
            POSTGRESQL_CLASSPATH_DIRECTORY, MIGRATION_FILE)
        .isNotNull();
    assertThat(onClasspath.toString())
        .as("the file is a main resource, not a test resource")
        .doesNotContain("test-classes");
    assertThat(POSTGRESQL_DIRECTORY.resolve(MIGRATION_FILE))
        .as("the file in the source tree")
        .isRegularFile();
  }

  @Test
  @DisplayName("Migration: the file is not under db/migration, which every database runs")
  void theFileIsNotUnderTheSharedLocation() throws IOException {
    assertThat(resource(POSTGRESQL_CLASSPATH_DIRECTORY + "/" + MIGRATION_FILE))
        .as("the file exists at the vendor location, so the shared one can be checked against it")
        .isNotNull();
    assertThat(resource(SHARED_CLASSPATH_DIRECTORY + "/" + MIGRATION_FILE))
        .as("Flyway scans db/migration recursively and H2 would run the indexes there")
        .isNull();
    try (Stream<Path> files = Files.walk(SHARED_DIRECTORY)) {
      assertThat(files.map(path -> path.getFileName().toString()).toList())
          .as("no file of db/migration, at any depth, carries version %d", MIGRATION_VERSION)
          .noneMatch(name -> versionOf(name) == MIGRATION_VERSION);
    }
  }

  @Test
  @DisplayName("Migration: the version is the next free one above the shared migrations")
  void theVersionIsTheNextFreeOneAboveTheSharedMigrations() throws IOException {
    assertThat(POSTGRESQL_DIRECTORY.resolve(MIGRATION_FILE))
        .as("the file at the vendor location")
        .isRegularFile();
    SortedSet<Integer> shared = versionsUnder(SHARED_DIRECTORY);
    SortedSet<Integer> vendor = versionsUnder(POSTGRESQL_DIRECTORY);

    assertThat(versionOf(MIGRATION_FILE)).isEqualTo(MIGRATION_VERSION);
    assertThat(shared.headSet(MIGRATION_VERSION))
        .as(
            "the shared migrations below the new one run from 1 to %d without a gap",
            MIGRATION_VERSION - 1)
        .containsExactlyElementsOf(IntStream.range(1, MIGRATION_VERSION).boxed().toList());
    assertThat(shared)
        .as("versions share one sequence across both locations: %d is not taken", MIGRATION_VERSION)
        .doesNotContain(MIGRATION_VERSION);
    assertThat(vendor)
        .as(
            "the PostgreSQL folder holds the group list indexes (15) and the audit timestamp index"
                + " (16), and none that repeats a shared version")
        .containsExactly(MIGRATION_VERSION, 16);
  }

  @Test
  @DisplayName(
      "Migration: the folder name is the id Spring Boot gives PostgreSQL; H2's folder holds V16")
  void theFolderNameIsTheVendorIdOfPostgreSql() throws IOException {
    assertThat(POSTGRESQL_DIRECTORY)
        .as("the folder that {vendor} resolves to on PostgreSQL")
        .isDirectory();
    assertThat(DatabaseDriver.fromProductName("PostgreSQL").getId())
        .isEqualTo(POSTGRESQL_DIRECTORY.getFileName().toString());
    // H2 resolves {vendor} to db/h2, which holds only the audit timestamp index (version 16), so
    // it never meets the PostgreSQL-only script of this change.
    assertThat(DatabaseDriver.fromProductName("H2").getId()).isEqualTo("h2");
    assertThat(versionsUnder(Path.of(MainFlywayLocations.MAIN_RESOURCES, "db", "h2")))
        .as("the folder for H2 holds exactly the audit timestamp index, version 16")
        .containsExactly(16);
  }

  // ---- the setting that selects it -------------------------------------------------------------

  @Test
  @DisplayName("Config: the main application.yml lists the shared and the vendor location")
  void theMainApplicationYamlListsBothLocations() {
    assertThat(MainFlywayLocations.ofMainApplicationYaml())
        .as("spring.flyway.locations in src/main/resources/application.yml")
        .containsExactly("classpath:db/migration", "classpath:db/{vendor}");
  }

  @Test
  @DisplayName(
      "Config: no profile file sets the location, so every profile that reaches PostgreSQL gets it")
  void noProfileFileSetsTheLocation() throws IOException {
    assertThat(MainFlywayLocations.profileFilesThatSetTheLocation())
        .as("profile files with their own spring.flyway.locations")
        .isEmpty();
  }

  // ---- what the real script holds --------------------------------------------------------------

  @Test
  @DisplayName("Script: every statement is one of the four allowed forms, and all four are there")
  void everyStatementIsOneOfTheFourAllowedForms() throws IOException {
    assertThat(Script.formViolations(realScript()))
        .as("statements of %s outside the four forms of design D-H", MIGRATION_FILE)
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Script: nothing is dropped, built concurrently, made unique, retyped or made not null")
  void nothingForbiddenIsInTheScript() throws IOException {
    assertThat(Script.forbiddenViolations(realScript()))
        .as("forbidden words in %s", MIGRATION_FILE)
        .isEmpty();
  }

  @Test
  @DisplayName("Script: both create index statements use if not exists")
  void bothCreateIndexUseIfNotExists() throws IOException {
    String script = realScript();

    assertThat(Script.createIndexCount(script))
        .as("create index statements in %s", MIGRATION_FILE)
        .isEqualTo(2);
    assertThat(Script.ifNotExistsViolations(script))
        .as("create index statements without if not exists")
        .isEmpty();
  }

  @Test
  @DisplayName("Script: analyze is the last statement, after the statistics target")
  void analyzeIsTheLastStatement() throws IOException {
    assertThat(Script.analyzeLastViolations(realScript()))
        .as(
            "analyze must follow the statistics target, because a new target has no effect until then")
        .isEmpty();
  }

  @Test
  @DisplayName("Script: it carries no non-transactional configuration")
  void itCarriesNoNonTransactionalConfiguration() throws IOException {
    String script = realScript();
    List<String> beside = new ArrayList<>();
    try (Stream<Path> files = Files.list(POSTGRESQL_DIRECTORY)) {
      files.map(path -> path.getFileName().toString()).sorted().forEach(beside::add);
    }

    assertThat(Script.configurationViolations(script, beside))
        .as("executeInTransaction or a configuration file beside %s", MIGRATION_FILE)
        .isEmpty();
    assertThat(resource(POSTGRESQL_CLASSPATH_DIRECTORY + "/" + MIGRATION_FILE + ".conf"))
        .as("no script configuration file on the classpath")
        .isNull();
  }

  // ---- the checks themselves, tried on scripts that are not the production file ----------------

  @Test
  @DisplayName("Checker: the script of design D-H passes every check")
  void theDesignScriptPasses() {
    assertThat(Script.allViolations(DESIGN_SCRIPT, List.of(MIGRATION_FILE))).isEmpty();
  }

  @Test
  @DisplayName("Checker: comments, case, spacing and the public schema do not change the verdict")
  void commentsCaseSpacingAndTheSchemaPrefixDoNotChangeTheVerdict() {
    String script =
        """
        -- The indexes of the group list; drop index never appears here.
        /* create index concurrently would be refused outside a comment */
        CREATE INDEX IF NOT EXISTS idx_intent_specification_created_at
            ON public.intent_specification USING btree ( created_at );

        create index if not exists idx_intent_specification_spec_key_bytes
          on intent_specification ( spec_key text_pattern_ops ) ;
        ALTER TABLE intent_specification
          ALTER COLUMN spec_key SET STATISTICS 10;
        Analyze   intent_specification
        """;

    assertThat(Script.allViolations(script, List.of(MIGRATION_FILE))).isEmpty();
  }

  static Stream<Arguments> scriptsThatMustBeRefused() {
    String createdAt =
        "create index if not exists idx_intent_specification_created_at on intent_specification (created_at);\n";
    String bytes =
        "create index if not exists idx_intent_specification_spec_key_bytes on intent_specification (spec_key text_pattern_ops);\n";
    String target = "alter table intent_specification alter column spec_key set statistics 10;\n";
    String analyze = "analyze intent_specification;\n";
    return Stream.of(
        Arguments.of(
            "a drop",
            createdAt
                + bytes
                + target
                + "drop index idx_intent_specification_spec_key;\n"
                + analyze,
            "drop"),
        Arguments.of(
            "a drop hidden behind a comment line",
            "-- harmless\ndrop table intent_specification;\n" + DESIGN_SCRIPT,
            "drop"),
        Arguments.of(
            "a concurrent build",
            "create index concurrently if not exists idx_intent_specification_created_at on intent_specification (created_at);\n"
                + bytes
                + target
                + analyze,
            "concurrently"),
        Arguments.of(
            "a unique index",
            "create unique index if not exists idx_intent_specification_created_at on intent_specification (created_at);\n"
                + bytes
                + target
                + analyze,
            "unique"),
        Arguments.of(
            "a type change",
            createdAt
                + bytes
                + "alter table intent_specification alter column spec_key type text;\n"
                + target
                + analyze,
            "type"),
        Arguments.of(
            "a data type change",
            createdAt
                + bytes
                + "alter table intent_specification alter column spec_key set data type text;\n"
                + target
                + analyze,
            "type"),
        Arguments.of(
            "a not null",
            createdAt
                + bytes
                + "alter table intent_specification alter column created_at set not null;\n"
                + target
                + analyze,
            "not null"),
        Arguments.of(
            "a create index without if not exists",
            "create index idx_intent_specification_created_at on intent_specification (created_at);\n"
                + bytes
                + target
                + analyze,
            "if not exists"),
        Arguments.of(
            "a second index without if not exists",
            createdAt
                + "create index idx_intent_specification_spec_key_bytes on intent_specification (spec_key text_pattern_ops);\n"
                + target
                + analyze,
            "if not exists"),
        Arguments.of(
            "an analyze that is not last", createdAt + bytes + analyze + target, "analyze"),
        Arguments.of("no analyze", createdAt + bytes + target, "analyze"),
        Arguments.of("a missing statistics target", createdAt + bytes + analyze, "statistics"),
        Arguments.of(
            "another statistics target",
            createdAt
                + bytes
                + "alter table intent_specification alter column spec_key set statistics 100;\n"
                + analyze,
            "allowed"),
        Arguments.of(
            "an index on another column",
            createdAt
                + bytes
                + "create index if not exists idx_intent_specification_name on intent_specification (name);\n"
                + target
                + analyze,
            "allowed"),
        Arguments.of(
            "an operator class other than text_pattern_ops",
            createdAt
                + "create index if not exists idx_intent_specification_spec_key_bytes on intent_specification (spec_key varchar_pattern_ops);\n"
                + target
                + analyze,
            "allowed"),
        Arguments.of("an empty script", "-- nothing\n", "statement"),
        Arguments.of(
            "a non-transactional configuration in a comment",
            "-- executeInTransaction=false\n" + DESIGN_SCRIPT,
            "executeInTransaction"));
  }

  @ParameterizedTest(name = "{0} is refused")
  @MethodSource("scriptsThatMustBeRefused")
  @DisplayName("Checker: a script that breaks a rule is refused, with a reason that names it")
  void aScriptThatBreaksARuleIsRefused(String broken, String script, String reasonMentions) {
    List<String> violations = Script.allViolations(script, List.of(MIGRATION_FILE));

    assertThat(violations).as("violations of a script with %s", broken).isNotEmpty();
    assertThat(String.join("\n", violations).toLowerCase(Locale.ROOT))
        .as("the reason names the rule")
        .contains(reasonMentions.toLowerCase(Locale.ROOT));
  }

  @Test
  @DisplayName("Checker: a configuration file beside the script is refused")
  void aConfigurationFileBesideTheScriptIsRefused() {
    List<String> violations =
        Script.configurationViolations(
            DESIGN_SCRIPT, List.of(MIGRATION_FILE, MIGRATION_FILE + ".conf"));

    assertThat(violations).singleElement().asString().contains(".conf");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static URL resource(String path) {
    return GroupListMigrationTest.class.getClassLoader().getResource(path);
  }

  private static String realScript() throws IOException {
    Path file = POSTGRESQL_DIRECTORY.resolve(MIGRATION_FILE);
    assertThat(file)
        .as(
            "the migration %s/%s that this check reads",
            POSTGRESQL_CLASSPATH_DIRECTORY, MIGRATION_FILE)
        .isRegularFile();
    return Files.readString(file, StandardCharsets.UTF_8);
  }

  private static int versionOf(String fileName) {
    Matcher matcher = VERSIONED_FILE.matcher(fileName);
    return matcher.matches() ? Integer.parseInt(matcher.group(1)) : -1;
  }

  private static SortedSet<Integer> versionsUnder(Path directory) throws IOException {
    SortedSet<Integer> versions = new TreeSet<>();
    if (Files.isDirectory(directory)) {
      try (Stream<Path> files = Files.walk(directory)) {
        files
            .map(path -> versionOf(path.getFileName().toString()))
            .filter(version -> version >= 0)
            .forEach(versions::add);
      }
    }
    return versions;
  }

  /**
   * The rules of design D-H for the script, as functions of its text. Each returns the reasons it
   * refuses the script, or an empty list.
   */
  static final class Script {

    private static final List<Pattern> ALLOWED_FORMS =
        List.of(
            Pattern.compile(
                "create index if not exists idx_intent_specification_created_at"
                    + " on (public\\.)?intent_specification( using btree)? \\(created_at\\)"),
            Pattern.compile(
                "create index if not exists idx_intent_specification_spec_key_bytes"
                    + " on (public\\.)?intent_specification( using btree)?"
                    + " \\(spec_key text_pattern_ops\\)"),
            Pattern.compile(
                "alter table (public\\.)?intent_specification"
                    + " alter column spec_key set statistics 10"),
            Pattern.compile("analyze (public\\.)?intent_specification"));

    private static final List<String> FORM_NAMES =
        List.of(
            "the index on created_at",
            "the text_pattern_ops index on spec_key",
            "the statistics target of 10 on spec_key",
            "analyze");

    private static final List<Pattern> FORBIDDEN =
        List.of(
            Pattern.compile("\\bdrop\\b"),
            Pattern.compile("\\bconcurrently\\b"),
            Pattern.compile("\\bunique\\b"),
            Pattern.compile("\\bnot null\\b"),
            Pattern.compile("\\b(set data type|type)\\b"),
            Pattern.compile("\\b(rename|truncate|delete|insert|update|commit|begin)\\b"));

    private Script() {}

    /** The statements: comments removed, split at semicolons, lower case, spaces collapsed. */
    static List<String> statements(String script) {
      String withoutComments =
          script.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", " ");
      List<String> statements = new ArrayList<>();
      for (String part : withoutComments.split(";")) {
        String statement =
            part.toLowerCase(Locale.ROOT)
                .replaceAll("\\s+", " ")
                .replaceAll("\\s*\\(\\s*", " (")
                .replaceAll("\\s*\\)", ")")
                .trim();
        if (!statement.isEmpty()) {
          statements.add(statement);
        }
      }
      return statements;
    }

    static int createIndexCount(String script) {
      return (int) statements(script).stream().filter(s -> s.startsWith("create index")).count();
    }

    static List<String> formViolations(String script) {
      List<String> violations = new ArrayList<>();
      List<String> statements = statements(script);
      if (statements.isEmpty()) {
        violations.add("the script holds no statement");
      }
      int[] seen = new int[ALLOWED_FORMS.size()];
      for (String statement : statements) {
        boolean allowed = false;
        for (int form = 0; form < ALLOWED_FORMS.size(); form++) {
          if (ALLOWED_FORMS.get(form).matcher(statement).matches()) {
            seen[form]++;
            allowed = true;
          }
        }
        if (!allowed) {
          violations.add("not one of the four allowed forms: " + statement);
        }
      }
      if (!statements.isEmpty()) {
        for (int form = 0; form < seen.length; form++) {
          if (seen[form] != 1) {
            violations.add(
                "expected " + FORM_NAMES.get(form) + " exactly once, found " + seen[form]);
          }
        }
      }
      return violations;
    }

    static List<String> forbiddenViolations(String script) {
      List<String> violations = new ArrayList<>();
      for (String statement : statements(script)) {
        for (Pattern forbidden : FORBIDDEN) {
          Matcher matcher = forbidden.matcher(statement);
          if (matcher.find()) {
            violations.add("forbidden word '" + matcher.group() + "' in: " + statement);
          }
        }
      }
      return violations;
    }

    static List<String> ifNotExistsViolations(String script) {
      return statements(script).stream()
          .filter(s -> s.startsWith("create index") && !s.startsWith("create index if not exists"))
          .map(s -> "create index without if not exists: " + s)
          .toList();
    }

    static List<String> analyzeLastViolations(String script) {
      List<String> statements = statements(script);
      if (statements.isEmpty() || !ALLOWED_FORMS.get(3).matcher(statements.getLast()).matches()) {
        return List.of(
            "analyze is not the last statement: "
                + (statements.isEmpty() ? "no statement" : statements.getLast()));
      }
      return List.of();
    }

    /** The text of the script and the names of the files beside it. */
    static List<String> configurationViolations(String script, List<String> filesBeside) {
      List<String> violations = new ArrayList<>();
      if (script.toLowerCase(Locale.ROOT).contains("executeintransaction")) {
        violations.add("the script names executeInTransaction");
      }
      filesBeside.stream()
          .filter(name -> name.endsWith(".conf"))
          .forEach(
              name -> violations.add("a script configuration file beside the script: " + name));
      return violations;
    }

    static List<String> allViolations(String script, List<String> filesBeside) {
      List<String> violations = new ArrayList<>();
      violations.addAll(formViolations(script));
      violations.addAll(forbiddenViolations(script));
      violations.addAll(ifNotExistsViolations(script));
      violations.addAll(analyzeLastViolations(script));
      violations.addAll(configurationViolations(script, filesBeside));
      return violations;
    }
  }
}
