package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The audit timestamp indexes and the Flyway settings they need (OpenSpec change {@code
 * id-ms-audit-retention}, tasks 3.10 and 3.11 and design "Migration {@code V16}"). The purge reads
 * the oldest expired rows by {@code audit_timestamp}, and the table had no index on it.
 *
 * <ul>
 *   <li>On H2 the index is created through the two locations the main {@code application.yml} sets,
 *       the shared one and {@code db/{vendor}}, which Spring Boot resolves to {@code db/h2}; the
 *       shared location alone does not create it. The H2 file stays the plain index only: no {@code
 *       concurrently}, no {@code where} clause and no second index, because H2 has no partial
 *       index.
 *   <li>On PostgreSQL the file holds two statements, in this order: the plain {@code create index
 *       concurrently if not exists} on {@code id_ms_audit (audit_timestamp)}, which the purge's
 *       second step and its oldest-first order use, and the partial index {@code
 *       idx_id_ms_audit_allowed_read_audit_timestamp} on the same column, whose {@code where}
 *       clause is the allowed-read predicate of {@code AuditRetentionBatch} (the owner's decision
 *       of 2026-11-11). PostgreSQL uses a partial index only when the conditions of the query imply
 *       the predicate of the index, so the two texts must not drift: the pin reads the private
 *       constant of the batch by reflection and compares it with the {@code where} clause of the
 *       file. Flyway runs a script that holds only concurrent index builds outside a transaction,
 *       with no configuration file. The check on the script is part of this class so that it can be
 *       tried on scripts that are not the production file: a check that no script can fail proves
 *       nothing, so each rule has a case that must be refused.
 *   <li>The main {@code application.yml} sets Flyway's PostgreSQL transactional lock to false, so
 *       that the concurrent build does not wait on Flyway's own lock transaction. The name is the
 *       one Spring Boot 4.1.1 reads: the value is bound to Boot's own {@link FlywayProperties}.
 * </ul>
 *
 * <p>The layout assertions (which versions each folder holds) are in {@code
 * GroupListMigrationTest}. The PostgreSQL leg, the migration running on a populated table with
 * concurrent writes and the plans of the two purge steps, is shown on the kind stack (task 5.3).
 */
class AuditTimestampIndexMigrationTest {

  private static final String INDEX = "idx_id_ms_audit_audit_timestamp";
  private static final String FILE_NAME = "V16__add_audit_timestamp_index.sql";
  private static final Path POSTGRESQL_FILE =
      Path.of(MainFlywayLocations.MAIN_RESOURCES, "db", "postgresql", FILE_NAME);
  private static final Path H2_FILE =
      Path.of(MainFlywayLocations.MAIN_RESOURCES, "db", "h2", FILE_NAME);
  private static final Path SHARED_DIRECTORY =
      Path.of(MainFlywayLocations.MAIN_RESOURCES, "db", "migration");

  // ---- H2: the index through both locations ----------------------------------------------------

  /** What Flyway and the schema looked like after one start. */
  private record Outcome(
      Throwable startupFailure,
      List<String> appliedVersions,
      long failedRows,
      List<String> indexesOnAuditTimestamp) {}

  private static Outcome start(String locations) {
    AtomicReference<Outcome> outcome = new AtomicReference<>();
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class))
        .withPropertyValues(
            "spring.datasource.url=jdbc:h2:mem:audit-timestamp-index-"
                + UUID.randomUUID()
                + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "spring.flyway.enabled=true",
            "spring.flyway.locations=" + locations)
        .run(
            context -> {
              if (context.getStartupFailure() != null) {
                outcome.set(new Outcome(context.getStartupFailure(), List.of(), 0, List.of()));
                return;
              }
              JdbcTemplate jdbc = new JdbcTemplate(context.getBean(DataSource.class));
              outcome.set(
                  new Outcome(
                      null,
                      jdbc.queryForList(
                          "select version from flyway_schema_history"
                              + " where success = true and version is not null"
                              + " order by installed_rank",
                          String.class),
                      jdbc.queryForObject(
                          "select count(*) from flyway_schema_history where success = false",
                          Long.class),
                      jdbc.queryForList(
                          "select lower(INDEX_NAME) from INFORMATION_SCHEMA.INDEX_COLUMNS"
                              + " where lower(TABLE_NAME) = 'id_ms_audit'"
                              + " and lower(COLUMN_NAME) = 'audit_timestamp' order by 1",
                          String.class)));
            });
    return outcome.get();
  }

  @Test
  @DisplayName(
      "Index: through the locations of the main application.yml H2 applies V16 and gets the index on audit_timestamp")
  void theMainLocationsGiveH2TheIndex() {
    Outcome outcome = start(String.join(",", MainFlywayLocations.ofMainApplicationYaml()));

    assertThat(outcome.startupFailure()).as("the context started").isNull();
    assertThat(outcome.failedRows()).as("failed rows in the history").isZero();
    assertThat(outcome.appliedVersions())
        .as(
            "H2 applies the shared V1 to V14 and V17 and its own V16, never the PostgreSQL-only V15")
        .containsExactly(
            "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "14", "16", "17");
    assertThat(outcome.indexesOnAuditTimestamp())
        .as("indexes whose column is audit_timestamp on id_ms_audit")
        .containsExactly(INDEX);
  }

  @Test
  @DisplayName("Index: the shared location alone does not create it, which is why db/h2 exists")
  void theSharedLocationAloneGivesH2NoIndex() {
    Outcome outcome = start("classpath:db/migration");

    assertThat(outcome.startupFailure()).as("the context started").isNull();
    assertThat(outcome.appliedVersions()).doesNotContain("16");
    assertThat(outcome.indexesOnAuditTimestamp()).isEmpty();
  }

  @Test
  @DisplayName(
      "Index: the H2 file is the plain index only, without concurrently, without a where clause and without a second index")
  void theH2FileIsThePlainIndexOnly() throws IOException {
    assertThat(H2_FILE).as("the migration for H2").isRegularFile();

    assertThat(Script.h2Violations(Files.readString(H2_FILE, StandardCharsets.UTF_8)))
        .as("what %s breaks for H2", FILE_NAME)
        .isEmpty();
  }

  // ---- PostgreSQL: the plain index, then the partial one, each a concurrent build --------------

  @Test
  @DisplayName(
      "Index: the PostgreSQL V16 file is the plain index and then the partial allowed-read index, each a create index concurrently if not exists on id_ms_audit (audit_timestamp)")
  void thePostgreSqlFileIsTheTwoConcurrentBuilds() throws IOException {
    assertThat(POSTGRESQL_FILE).as("the migration for PostgreSQL").isRegularFile();
    List<String> beside = new ArrayList<>();
    try (Stream<Path> files = Files.list(POSTGRESQL_FILE.getParent())) {
      files.map(path -> path.getFileName().toString()).sorted().forEach(beside::add);
    }

    assertThat(
            Script.violations(
                Files.readString(POSTGRESQL_FILE, StandardCharsets.UTF_8),
                beside,
                allowedReadPredicateOfTheBatch()))
        .as("what %s breaks", FILE_NAME)
        .isEmpty();
    ClassLoader classes = AuditTimestampIndexMigrationTest.class.getClassLoader();
    assertThat(classes.getResource("db/postgresql/" + FILE_NAME))
        .as("the file is a main resource on the classpath")
        .isNotNull();
    assertThat(classes.getResource("db/postgresql/" + FILE_NAME + ".conf"))
        .as("no script configuration file, so Flyway decides the transaction from the statement")
        .isNull();
  }

  @Test
  @DisplayName(
      "Index: the where clause of the partial index is the allowed-read predicate of AuditRetentionBatch, read from the class")
  void thePartialIndexHasThePredicateOfTheBatch() throws IOException {
    List<String> statements =
        Script.statements(Files.readString(POSTGRESQL_FILE, StandardCharsets.UTF_8));

    assertThat(statements)
        .as("the statements of %s: the partial index is the second", FILE_NAME)
        .hasSize(2);
    assertThat(Script.whereClauseOf(statements.get(1)))
        .as(
            "the where clause of the second statement of %s: PostgreSQL uses a partial index only"
                + " when the conditions of the query imply its predicate, so it must be the"
                + " allowed-read predicate of AuditRetentionBatch",
            FILE_NAME)
        .contains(allowedReadPredicateOfTheBatch());
  }

  @Test
  @DisplayName(
      "Predicate: the constant read by reflection from AuditRetentionBatch is the allowed-read predicate of the design")
  void theBatchPredicateIsReadByReflection() {
    assertThat(allowedReadPredicateOfTheBatch())
        .as("ALLOWED_READ of AuditRetentionBatch, read by reflection, after its leading ' and '")
        .isEqualTo(DESIGN_PREDICATE_NORMALISED);
  }

  /**
   * The text {@code AuditRetentionBatch} adds to the select of an expired row to take the
   * allowed-read class only, normalised like the statements of the script and without its leading
   * {@code " and "}. The constant is private, so it is read by reflection; no production code
   * changes for it.
   */
  private static String allowedReadPredicateOfTheBatch() {
    String constant;
    try {
      Field field = AuditRetentionBatch.class.getDeclaredField("ALLOWED_READ");
      field.setAccessible(true);
      constant = (String) field.get(null);
    } catch (ReflectiveOperationException | ClassCastException e) {
      throw new AssertionError(
          "AuditRetentionBatch has no static String constant ALLOWED_READ to read", e);
    }
    String leading = " and ";
    assertThat(constant)
        .as("ALLOWED_READ of AuditRetentionBatch, which is appended to a where clause")
        .startsWith(leading);
    return Script.normalise(constant.substring(leading.length()));
  }

  @Test
  @DisplayName(
      "Index: no V16 file sits in the shared folder, where H2 would meet the concurrent build")
  void noV16FileIsInTheSharedFolder() throws IOException {
    assertThat(POSTGRESQL_FILE).as("the file that must be elsewhere").isRegularFile();
    try (Stream<Path> files = Files.walk(SHARED_DIRECTORY)) {
      assertThat(files.map(path -> path.getFileName().toString()).toList())
          .as("no file of db/migration, at any depth, is a version 16")
          .noneMatch(name -> name.startsWith("V16__"));
    }
  }

  // ---- the checker, tried on scripts that are not the production file --------------------------

  /** The first statement of the design: the plain index. */
  private static final String PLAIN_BUILD =
      "create index concurrently if not exists idx_id_ms_audit_audit_timestamp"
          + " on id_ms_audit (audit_timestamp)";

  /** The allowed-read predicate as the design states it, which is the {@code where} clause. */
  private static final String DESIGN_PREDICATE =
      "decision in ('ALLOW', 'OBSERVE_ALLOW')"
          + " and (operation like 'GET %' or operation like 'HEAD %')";

  private static final String DESIGN_PREDICATE_NORMALISED = Script.normalise(DESIGN_PREDICATE);

  /** The second statement of the design: the partial index. */
  private static final String PARTIAL_BUILD =
      "create index concurrently if not exists idx_id_ms_audit_allowed_read_audit_timestamp"
          + " on id_ms_audit (audit_timestamp) where "
          + DESIGN_PREDICATE;

  /** The script as design.md states it. */
  static final String DESIGN_SCRIPT = PLAIN_BUILD + ";\n" + PARTIAL_BUILD + ";\n";

  // the reasons the checker gives, as the cases below look them up (lower case)
  private static final String TWO_STATEMENTS = "two statements";
  private static final String NOT_CONCURRENT = "is not concurrently";
  private static final String NO_IF_NOT_EXISTS = "has no if not exists";
  private static final String NOT_ALLOWED = "not the allowed";
  private static final String NO_WHERE = "has no where clause";
  private static final String DIFFERENT_WHERE = "where clause is not the allowed-read predicate";
  private static final String BEYOND_TWO = "beyond the two";
  private static final String EXECUTE_IN_TRANSACTION = "executeintransaction";

  @Test
  @DisplayName("Checker: the script of the design passes")
  void theDesignScriptPasses() {
    assertThat(Script.violations(DESIGN_SCRIPT, List.of(FILE_NAME), DESIGN_PREDICATE_NORMALISED))
        .isEmpty();
  }

  @Test
  @DisplayName(
      "Checker: comments, case of keywords, spacing, line breaks and the public schema do not change the verdict")
  void commentsCaseSpacingAndTheSchemaPrefixDoNotChangeTheVerdict() {
    String script =
        """
        -- The purge reads the oldest rows by this column; drop index never appears here.
        /* create index if not exists would be refused outside a comment */
        CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_id_ms_audit_audit_timestamp
            ON public.id_ms_audit USING btree ( audit_timestamp );

        -- the allowed-read class only: one comment, then the partial index
        CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_id_ms_audit_allowed_read_audit_timestamp
            ON public.id_ms_audit USING btree ( audit_timestamp )
            WHERE decision IN ( 'ALLOW' , 'OBSERVE_ALLOW' )
              AND ( operation LIKE 'GET %'
                 OR operation LIKE 'HEAD %' )
        """;

    assertThat(Script.violations(script, List.of(FILE_NAME), DESIGN_PREDICATE_NORMALISED))
        .isEmpty();
  }

  /** One of the two statements of the design, with the name of its index. */
  private record Build(int number, String text, String indexName) {}

  /** A way to break one statement, and the reason the checker must give for it. */
  private record Break(String description, UnaryOperator<String> apply, String reason) {}

  private static List<Break> waysToBreak(Build build) {
    return List.of(
        new Break(
            "a build that is not concurrent",
            statement -> statement.replace(" concurrently", ""),
            NOT_CONCURRENT),
        new Break(
            "a build without if not exists",
            statement -> statement.replace(" if not exists", ""),
            NO_IF_NOT_EXISTS),
        new Break(
            "another column",
            statement -> statement.replace("(audit_timestamp)", "(operation)"),
            NOT_ALLOWED),
        new Break(
            "another table",
            statement -> statement.replace("on id_ms_audit", "on intent_specification"),
            NOT_ALLOWED),
        new Break(
            "another index name",
            statement -> statement.replace(build.indexName(), "idx_audit_time"),
            NOT_ALLOWED),
        new Break(
            "a unique index",
            statement -> statement.replace("create index", "create unique index"),
            NOT_ALLOWED));
  }

  /** A script, the statement the checker must name (0 for the script as a whole) and why. */
  private static Arguments refused(String broken, String script, int statement, String reason) {
    return Arguments.of(broken, script, statement, reason);
  }

  static Stream<Arguments> scriptsThatMustBeRefused() {
    Stream.Builder<Arguments> cases = Stream.builder();

    // every rule of the plain build holds for each of the two statements
    Build plain = new Build(1, PLAIN_BUILD, "idx_id_ms_audit_audit_timestamp");
    Build partial = new Build(2, PARTIAL_BUILD, "idx_id_ms_audit_allowed_read_audit_timestamp");
    for (Break way : waysToBreak(plain)) {
      cases.add(
          refused(
              "statement 1 with " + way.description(),
              way.apply().apply(PLAIN_BUILD) + ";\n" + PARTIAL_BUILD + ";\n",
              plain.number(),
              way.reason()));
    }
    for (Break way : waysToBreak(partial)) {
      cases.add(
          refused(
              "statement 2 with " + way.description(),
              PLAIN_BUILD + ";\n" + way.apply().apply(PARTIAL_BUILD) + ";\n",
              partial.number(),
              way.reason()));
    }

    // the partial index without its where clause, or with another one
    cases.add(
        refused(
            "the partial index without a where clause",
            PLAIN_BUILD + ";\n" + PARTIAL_BUILD.replace(" where " + DESIGN_PREDICATE, "") + ";\n",
            2,
            NO_WHERE));
    for (String[] drift : predicatesThatAreNotTheDesignPredicate()) {
      cases.add(
          refused(
              "the partial index with a where clause that is " + drift[0],
              PLAIN_BUILD + ";\n" + PARTIAL_BUILD.replace(DESIGN_PREDICATE, drift[1]) + ";\n",
              2,
              DIFFERENT_WHERE));
    }

    // the number, the order and the content of the statements
    cases.add(
        refused(
            "the plain index with a where clause",
            PLAIN_BUILD + " where " + DESIGN_PREDICATE + ";\n" + PARTIAL_BUILD + ";\n",
            1,
            NOT_ALLOWED));
    cases.add(
        refused(
            "only the plain index, which is the file before the partial index",
            PLAIN_BUILD + ";\n",
            0,
            TWO_STATEMENTS));
    cases.add(refused("only the partial index", PARTIAL_BUILD + ";\n", 0, TWO_STATEMENTS));
    cases.add(refused("no statement", "-- nothing\n", 0, TWO_STATEMENTS));
    cases.add(
        refused(
            "a third statement, which would run the script in a transaction",
            DESIGN_SCRIPT + "analyze id_ms_audit;",
            0,
            TWO_STATEMENTS));
    cases.add(
        refused(
            "a third statement, named as the one beyond the two",
            DESIGN_SCRIPT + "analyze id_ms_audit;",
            3,
            BEYOND_TWO));
    cases.add(
        refused(
            "the plain index twice", PLAIN_BUILD + ";\n" + PLAIN_BUILD + ";\n", 2, NOT_ALLOWED));
    cases.add(
        refused(
            "the statements in the wrong order, the first being the partial index",
            PARTIAL_BUILD + ";\n" + PLAIN_BUILD + ";\n",
            1,
            NOT_ALLOWED));
    cases.add(
        refused(
            "the statements in the wrong order, the second being the plain index",
            PARTIAL_BUILD + ";\n" + PLAIN_BUILD + ";\n",
            2,
            NOT_ALLOWED));
    cases.add(
        refused(
            "a non-transactional configuration named in a comment",
            "-- executeInTransaction=false\n" + DESIGN_SCRIPT,
            0,
            EXECUTE_IN_TRANSACTION));
    return cases.build();
  }

  /**
   * Where clauses that are not the allowed-read predicate: each drops, adds or changes one thing.
   * PostgreSQL could not prove that a query on the allowed-read class implies any of them. The text
   * is the whole predicate, as {@code PARTIAL_BUILD} holds it.
   */
  private static List<String[]> predicatesThatAreNotTheDesignPredicate() {
    String reads = "(operation like 'GET %' or operation like 'HEAD %')";
    String decisions = "decision in ('ALLOW', 'OBSERVE_ALLOW')";
    return List.of(
        new String[] {
          "only ALLOW, with OBSERVE_ALLOW dropped", "decision in ('ALLOW') and " + reads
        },
        new String[] {
          "only OBSERVE_ALLOW, with ALLOW dropped", "decision in ('OBSERVE_ALLOW') and " + reads
        },
        new String[] {"without the decision condition", reads},
        new String[] {
          "with HEAD dropped, GET only in brackets", decisions + " and (operation like 'GET %')"
        },
        new String[] {
          "with HEAD dropped, GET only without brackets", decisions + " and operation like 'GET %'"
        },
        new String[] {
          "with GET dropped, HEAD only in brackets", decisions + " and (operation like 'HEAD %')"
        },
        new String[] {"without the operation condition", decisions},
        new String[] {"with OR between the two conditions", decisions + " or " + reads},
        new String[] {
          "with AND between GET and HEAD",
          decisions + " and (operation like 'GET %' and operation like 'HEAD %')"
        },
        new String[] {"with the two conditions swapped", reads + " and " + decisions},
        new String[] {
          "with the decisions in lower case", "decision in ('allow', 'observe_allow') and " + reads
        },
        new String[] {
          "with a prefix that has no space after the method",
          decisions + " and (operation like 'GET%' or operation like 'HEAD%')"
        },
        new String[] {
          "with a prefix that has two spaces after the method",
          decisions + " and (operation like 'GET  %' or operation like 'HEAD  %')"
        },
        new String[] {
          "with one more condition at the end", decisions + " and " + reads + " and true"
        });
  }

  @ParameterizedTest(name = "{0} is refused")
  @MethodSource("scriptsThatMustBeRefused")
  @DisplayName("Checker: a script that breaks a rule is refused, with a reason that names it")
  void aScriptThatBreaksARuleIsRefused(
      String broken, String script, int statement, String reasonMentions) {
    List<String> violations =
        Script.violations(script, List.of(FILE_NAME), DESIGN_PREDICATE_NORMALISED);

    assertThat(violations).as("violations of a script with %s", broken).isNotEmpty();
    String named = statement == 0 ? "" : "statement " + statement + ":";
    assertThat(violations)
        .as("a reason that names %s and the rule: %s", named, reasonMentions)
        .anyMatch(
            violation ->
                violation.toLowerCase(Locale.ROOT).contains(named)
                    && violation.toLowerCase(Locale.ROOT).contains(reasonMentions));
  }

  @Test
  @DisplayName(
      "Checker: a change to the predicate of the batch that the file does not follow is refused")
  void aChangedPredicateOfTheBatchIsRefused() {
    String changedInTheBatch = DESIGN_PREDICATE_NORMALISED + " and decision is not null";

    List<String> violations =
        Script.violations(DESIGN_SCRIPT, List.of(FILE_NAME), changedInTheBatch);

    assertThat(violations).singleElement().asString().contains(DIFFERENT_WHERE);
  }

  @Test
  @DisplayName("Checker: a configuration file beside the script is refused")
  void aConfigurationFileBesideTheScriptIsRefused() {
    List<String> violations =
        Script.violations(
            DESIGN_SCRIPT, List.of(FILE_NAME, FILE_NAME + ".conf"), DESIGN_PREDICATE_NORMALISED);

    assertThat(violations).singleElement().asString().contains(".conf");
  }

  // ---- the checker for the H2 file, tried on scripts that are not the production file ----------

  /** The H2 file as design.md states it: the plain index, not concurrent. */
  private static final String H2_DESIGN_SCRIPT =
      "create index if not exists idx_id_ms_audit_audit_timestamp"
          + " on id_ms_audit (audit_timestamp);\n";

  @Test
  @DisplayName("H2 checker: the plain index passes, whatever its case, spacing and comments")
  void theH2PlainIndexPasses() {
    assertThat(Script.h2Violations(H2_DESIGN_SCRIPT)).isEmpty();
    assertThat(
            Script.h2Violations(
                """
                -- H2 has no partial index and no concurrent build
                CREATE INDEX IF NOT EXISTS idx_id_ms_audit_audit_timestamp
                    ON public.id_ms_audit USING btree ( audit_timestamp )
                """))
        .isEmpty();
  }

  static Stream<Arguments> h2ScriptsThatMustBeRefused() {
    return Stream.of(
        Arguments.of(
            "a concurrent build",
            "create index concurrently if not exists idx_id_ms_audit_audit_timestamp"
                + " on id_ms_audit (audit_timestamp);",
            "is concurrently"),
        Arguments.of(
            "a where clause on the plain index",
            "create index if not exists idx_id_ms_audit_audit_timestamp"
                + " on id_ms_audit (audit_timestamp) where "
                + DESIGN_PREDICATE
                + ";",
            "where clause"),
        Arguments.of(
            "the partial index instead of the plain one",
            "create index if not exists idx_id_ms_audit_allowed_read_audit_timestamp"
                + " on id_ms_audit (audit_timestamp) where "
                + DESIGN_PREDICATE
                + ";",
            "not the allowed"),
        Arguments.of(
            "a second index without a where clause",
            H2_DESIGN_SCRIPT
                + "create index if not exists idx_id_ms_audit_allowed_read_audit_timestamp"
                + " on id_ms_audit (audit_timestamp);",
            "one statement"),
        Arguments.of("the two statements of the PostgreSQL file", DESIGN_SCRIPT, "one statement"),
        Arguments.of(
            "a second statement", H2_DESIGN_SCRIPT + "analyze id_ms_audit;", "one statement"),
        Arguments.of("no statement", "-- nothing\n", "one statement"),
        Arguments.of(
            "another column",
            "create index if not exists idx_id_ms_audit_audit_timestamp on id_ms_audit (operation);",
            "not the allowed"),
        Arguments.of(
            "another table",
            "create index if not exists idx_id_ms_audit_audit_timestamp"
                + " on intent_specification (audit_timestamp);",
            "not the allowed"),
        Arguments.of(
            "another index name",
            "create index if not exists idx_audit_time on id_ms_audit (audit_timestamp);",
            "not the allowed"),
        Arguments.of(
            "a unique index",
            "create unique index if not exists idx_id_ms_audit_audit_timestamp"
                + " on id_ms_audit (audit_timestamp);",
            "not the allowed"));
  }

  @ParameterizedTest(name = "{0} is refused")
  @MethodSource("h2ScriptsThatMustBeRefused")
  @DisplayName("H2 checker: a script that is more than the plain index is refused, with a reason")
  void anH2ScriptThatIsMoreThanThePlainIndexIsRefused(
      String broken, String script, String reasonMentions) {
    List<String> violations = Script.h2Violations(script);

    assertThat(violations).as("violations of an H2 script with %s", broken).isNotEmpty();
    assertThat(String.join("\n", violations).toLowerCase(Locale.ROOT))
        .as("the reason names the rule")
        .contains(reasonMentions);
  }

  // ---- the Flyway lock setting -----------------------------------------------------------------

  @Test
  @DisplayName(
      "Config: the main application.yml sets spring.flyway.postgresql.transactional-lock to false")
  void theMainApplicationYamlTurnsTheTransactionalLockOff() {
    FlywayProperties flyway =
        MainApplicationYaml.binder()
            .bind("spring.flyway", FlywayProperties.class)
            .orElseThrow(
                () ->
                    new AssertionError("src/main/resources/application.yml sets no spring.flyway"));

    assertThat(flyway.getPostgresql().getTransactionalLock())
        .as(
            "spring.flyway.postgresql.transactional-lock in src/main/resources/application.yml:"
                + " with the default, Flyway's transactional advisory lock can make the concurrent"
                + " index build of V16 wait on Flyway's own transaction")
        .isFalse();
  }

  @Test
  @DisplayName(
      "Config: without that setting Boot leaves the lock unset, so the check above can fail")
  void withoutTheSettingTheLockIsUnset() {
    assertThat(new FlywayProperties().getPostgresql().getTransactionalLock()).isNull();
  }

  @Test
  @DisplayName("Config: the Flyway locations of the main application.yml are unchanged")
  void theLocationsAreUnchanged() {
    assertThat(MainFlywayLocations.ofMainApplicationYaml())
        .containsExactly("classpath:db/migration", "classpath:db/{vendor}");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** What the V16 scripts may hold, as a function of their text. */
  static final class Script {

    /** The plain index of the PostgreSQL file, normalised. */
    private static final Pattern PLAIN =
        Pattern.compile(
            "create index concurrently if not exists idx_id_ms_audit_audit_timestamp"
                + " on (public\\.)?id_ms_audit( using btree)? \\(audit_timestamp\\)");

    /** The partial index up to, but not including, its where clause. */
    private static final String PARTIAL_HEAD =
        "create index concurrently if not exists idx_id_ms_audit_allowed_read_audit_timestamp"
            + " on (public\\.)?id_ms_audit( using btree)? \\(audit_timestamp\\)";

    private static final Pattern PARTIAL_WITHOUT_WHERE = Pattern.compile(PARTIAL_HEAD);

    /** The partial index; group 3 is its normalised where clause. */
    private static final Pattern PARTIAL = Pattern.compile(PARTIAL_HEAD + " where (.+)");

    /** The one index of the H2 file, normalised. */
    private static final Pattern H2_PLAIN =
        Pattern.compile(
            "create index if not exists idx_id_ms_audit_audit_timestamp"
                + " on (public\\.)?id_ms_audit( using btree)? \\(audit_timestamp\\)");

    private Script() {}

    /** The statements: comments removed, split at semicolons, each one normalised. */
    static List<String> statements(String script) {
      String withoutComments =
          script.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("--[^\\n]*", " ");
      List<String> statements = new ArrayList<>();
      for (String part : withoutComments.split(";")) {
        String statement = normalise(part);
        if (!statement.isEmpty()) {
          statements.add(statement);
        }
      }
      return statements;
    }

    /**
     * The text with everything outside single quotes in lower case and its whitespace collapsed, so
     * that the case of a keyword and the layout of the text do not change a verdict. Text inside
     * single quotes is kept exactly: a literal is sensitive to case and to spaces, and {@code
     * 'allow'} is not {@code 'ALLOW'}.
     */
    static String normalise(String sql) {
      String[] parts = sql.split("'", -1);
      StringBuilder normalised = new StringBuilder();
      for (int i = 0; i < parts.length; i++) {
        if (i > 0) {
          normalised.append('\'');
        }
        normalised.append(i % 2 == 0 ? normaliseOutsideQuotes(parts[i]) : parts[i]);
      }
      return normalised.toString().trim();
    }

    private static String normaliseOutsideQuotes(String text) {
      return text.toLowerCase(Locale.ROOT)
          .replaceAll("\\s+", " ")
          .replaceAll("\\s*\\(\\s*", " (")
          .replaceAll("\\s*\\)", ")")
          .replaceAll("\\s*,\\s*", ", ");
    }

    /** The where clause of a normalised partial-index statement, if it is one. */
    static Optional<String> whereClauseOf(String statement) {
      Matcher partial = PARTIAL.matcher(statement);
      return partial.matches() ? Optional.of(partial.group(3)) : Optional.empty();
    }

    /**
     * What the PostgreSQL script breaks: it holds two statements, the plain index and then the
     * partial one, whose where clause is {@code allowedReadPredicate} (normalised); each is a
     * concurrent build with {@code if not exists}; no configuration file sits beside it.
     */
    static List<String> violations(
        String script, List<String> filesBeside, String allowedReadPredicate) {
      List<String> violations = new ArrayList<>();
      List<String> statements = statements(script);
      if (statements.size() != 2) {
        violations.add(
            "expected two statements, the plain index and then the partial index, found "
                + statements.size());
      }
      for (int i = 0; i < statements.size(); i++) {
        String statement = statements.get(i);
        String which = "statement " + (i + 1) + ": ";
        if (!statement.contains("concurrently")) {
          violations.add(which + "the build is not concurrently: " + statement);
        }
        if (!statement.contains("if not exists")) {
          violations.add(which + "the build has no if not exists: " + statement);
        }
        if (i == 0) {
          if (!PLAIN.matcher(statement).matches()) {
            violations.add(which + "not the allowed plain index: " + statement);
          }
        } else if (i == 1) {
          violations.addAll(partialViolations(which, statement, allowedReadPredicate));
        } else {
          violations.add(which + "a statement beyond the two allowed: " + statement);
        }
      }
      if (script.toLowerCase(Locale.ROOT).contains("executeintransaction")) {
        violations.add("the script names executeInTransaction");
      }
      filesBeside.stream()
          .filter(name -> name.endsWith(".conf"))
          .forEach(
              name -> violations.add("a script configuration file beside the script: " + name));
      return violations;
    }

    private static List<String> partialViolations(
        String which, String statement, String allowedReadPredicate) {
      Optional<String> where = whereClauseOf(statement);
      if (where.isPresent()) {
        return where.get().equals(allowedReadPredicate)
            ? List.of()
            : List.of(
                which
                    + "the where clause is not the allowed-read predicate of AuditRetentionBatch:"
                    + " expected ["
                    + allowedReadPredicate
                    + "] but found ["
                    + where.get()
                    + "]");
      }
      if (PARTIAL_WITHOUT_WHERE.matcher(statement).matches()) {
        return List.of(which + "the partial index has no where clause: " + statement);
      }
      return List.of(which + "not the allowed partial index: " + statement);
    }

    /**
     * What the H2 script breaks: it holds one statement, the plain index, which is not concurrent
     * and has no where clause. H2 has no partial index, so a second index or a where clause is a
     * drift from the design, not an addition.
     */
    static List<String> h2Violations(String script) {
      List<String> violations = new ArrayList<>();
      List<String> statements = statements(script);
      if (statements.size() != 1) {
        violations.add("expected one statement, the plain index, found " + statements.size());
      }
      for (String statement : statements) {
        if (statement.contains("concurrently")) {
          violations.add("the H2 build is concurrently: " + statement);
        }
        if (statement.matches(".* where .*")) {
          violations.add("the H2 index has a where clause: " + statement);
        }
        if (!H2_PLAIN.matcher(statement).matches()) {
          violations.add("not the allowed H2 statement: " + statement);
        }
      }
      return violations;
    }
  }
}
