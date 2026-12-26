package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;

/**
 * Two guards of the audit retention change (OpenSpec change {@code id-ms-audit-retention}, task
 * 3.8; design "Database role" and "Scheduler"; capability {@code id-ms-audit-retention},
 * requirements "A run deletes expired rows by class in batches" and "At most one purge batch runs
 * at a time across replicas").
 *
 * <p><b>Append-only.</b> No class other than the purge deletes or updates a row of {@code
 * id_ms_audit}; that is what keeps the table append-only between purges. The scan reads the main
 * sources, takes the two purge classes out by their file names, and looks in every other file for
 * SQL or JPQL that deletes or updates the table (after comments are removed and split string
 * literals are joined, so a statement written over several lines or joined with {@code +} is seen)
 * and, in a file that names the audit entity or repository, for a call or declaration of a delete
 * or a merge. The scan itself is tried on sources that are not the production files, so a rule that
 * no source can break is caught: each rule has a case that must be refused, and the purge's own
 * text must be allowed by its name and refused under any other.
 *
 * <p><b>Scheduler.</b> The scheduler has two threads, so a long purge run cannot delay the webhook
 * relay. The setting is read from the main {@code application.yml}, since the test one replaces it,
 * and bound with Spring Boot's own properties class, so the name is one Boot reads.
 */
class AuditRetentionGuardsTest {

  private static final Path MAIN_JAVA = Path.of("src", "main", "java");

  /** The classes that may delete from the table, by file name. */
  private static final Set<String> PURGE_FILES =
      Set.of("AuditRetentionBatch.java", "AuditRetentionJob.java");

  // ---- append-only -----------------------------------------------------------------------------

  @Test
  @DisplayName("ID-AC-048: no class other than the purge deletes or updates id_ms_audit")
  void noClassOtherThanThePurgeDeletesOrUpdatesTheAuditTable() throws IOException {
    List<String> violations = new ArrayList<>();
    try (Stream<Path> files = Files.walk(MAIN_JAVA)) {
      for (Path file : files.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
        String source = Files.readString(file, StandardCharsets.UTF_8);
        for (String violation : Scan.violations(file.getFileName().toString(), source)) {
          violations.add(file + ": " + violation);
        }
      }
    }

    assertThat(violations)
        .as("deletes or updates of id_ms_audit outside AuditRetentionBatch and AuditRetentionJob")
        .isEmpty();
  }

  @Test
  @DisplayName("ID-AC-048: the scan reads the main sources, so the check above looks at real files")
  void theScanReadsTheMainSources() throws IOException {
    try (Stream<Path> files = Files.walk(MAIN_JAVA)) {
      List<String> names =
          files
              .map(path -> path.getFileName().toString())
              .filter(name -> name.endsWith(".java"))
              .toList();
      assertThat(names).contains("IdMsAuditService.java", "IdMsAuditRepository.java");
    }
  }

  static Stream<Arguments> sourcesThatMustBeRefused() {
    return Stream.of(
        Arguments.of(
            "a native delete",
            "em.createNativeQuery(\"delete from id_ms_audit where audit_id = ?\");"),
        Arguments.of(
            "a delete written over several lines and joined with plus",
            "String sql = \"delete \" + \"from\\n\" + \"   id_ms_audit \" + \"where 1 = 1\";"),
        Arguments.of(
            "a delete in a text block",
            "String sql = \"\"\"\n    DELETE FROM   id_ms_audit\n    WHERE audit_timestamp < ?\n    \"\"\";"),
        Arguments.of(
            "a native update",
            "jdbc.update(\"update id_ms_audit set reason_code = ? where audit_id = ?\");"),
        Arguments.of(
            "a JPQL delete",
            "em.createQuery(\"delete from IdMsAuditRecord r where r.auditTimestamp < :c\");"),
        Arguments.of(
            "a JPQL delete without from",
            "em.createQuery(\"delete IdMsAuditRecord r where r.auditTimestamp < :c\");"),
        Arguments.of(
            "a JPQL update", "em.createQuery(\"update IdMsAuditRecord r set r.result = 'X'\");"),
        Arguments.of("a truncate", "jdbc.execute(\"truncate table id_ms_audit\");"),
        Arguments.of(
            "a modifying query on the repository",
            "interface IdMsAuditRepository extends JpaRepository<IdMsAuditRecord, String> {"
                + " @Modifying @Query(\"select 1\") int x(); }"),
        Arguments.of(
            "a derived delete on the repository",
            "interface IdMsAuditRepository extends JpaRepository<IdMsAuditRecord, String> {"
                + " long deleteByAuditTimestampBefore(java.time.Instant cutoff); }"),
        Arguments.of(
            "a delete call on the repository",
            "class Other { IdMsAuditRepository repository; void x() { repository.deleteAll(); } }"),
        Arguments.of(
            "a delete of one record",
            "class Other { IdMsAuditRepository repository; void x(IdMsAuditRecord r) {"
                + " repository.delete(r); } }"),
        Arguments.of(
            "a merge of a record, which is an update",
            "class Other { jakarta.persistence.EntityManager em; void x(IdMsAuditRecord r) {"
                + " em.merge(r); } }"));
  }

  @ParameterizedTest(name = "{0} is refused")
  @MethodSource("sourcesThatMustBeRefused")
  @DisplayName("ID-AC-048: the scan refuses a source that breaks a rule, under any other file name")
  void aSourceThatBreaksARuleIsRefused(String broken, String source) {
    assertThat(Scan.violations("SomeOtherClass.java", source))
        .as("violations of a source with %s", broken)
        .isNotEmpty();
  }

  @ParameterizedTest(name = "{0} is allowed by name")
  @MethodSource("sourcesThatMustBeRefused")
  @DisplayName("ID-AC-048: the same text in AuditRetentionBatch or AuditRetentionJob is allowed")
  void thePurgeClassesAreAllowedByName(String broken, String source) {
    assertThat(Scan.violations("AuditRetentionBatch.java", source)).isEmpty();
    assertThat(Scan.violations("AuditRetentionJob.java", source)).isEmpty();
  }

  static Stream<Arguments> sourcesThatMustBeAllowed() {
    return Stream.of(
        Arguments.of(
            "the save of a record",
            "class IdMsAuditService { IdMsAuditRepository repository; void x(IdMsAuditRecord r) {"
                + " repository.save(r); } }"),
        Arguments.of(
            "a delete of another table",
            "jdbc.update(\"delete from intent_specification_subscription where id = ?\");"),
        Arguments.of(
            "a table whose name starts with the audit table's",
            "jdbc.update(\"delete from id_ms_audit_archive where id = ?\");"),
        Arguments.of(
            "a comment that mentions a delete",
            "// the purge runs delete from id_ms_audit elsewhere\n/* update id_ms_audit */ int x;"),
        Arguments.of(
            "a delete of a request attribute in a class that names the audit record",
            "class Other { IdMsAuditRecord r; void x(javax.servlet.ServletRequest q) {"
                + " q.removeAttribute(\"a\"); } }"),
        Arguments.of(
            "a select of audit rows",
            "em.createQuery(\"select r from IdMsAuditRecord r where r.result = 'SUCCESS'\");"));
  }

  @ParameterizedTest(name = "{0} is allowed")
  @MethodSource("sourcesThatMustBeAllowed")
  @DisplayName("ID-AC-048: the scan allows the writes and reads that do not delete or update")
  void aSourceThatBreaksNoRuleIsAllowed(String name, String source) {
    assertThat(Scan.violations("SomeOtherClass.java", source)).isEmpty();
  }

  /** The rules of the scan, as functions of a file name and its text. */
  static final class Scan {

    private static final List<Pattern> SQL =
        List.of(
            Pattern.compile("\\bdelete\\s+(from\\s+)?(id_ms_audit|idmsauditrecord)\\b"),
            Pattern.compile("\\bupdate\\s+(id_ms_audit|idmsauditrecord)\\b"),
            Pattern.compile("\\btruncate\\s+(table\\s+)?(id_ms_audit|idmsauditrecord)\\b"));

    /** Rules for a file that names the audit entity or repository. */
    private static final List<Pattern> CALLS =
        List.of(
            Pattern.compile("@modifying\\b"),
            Pattern.compile("\\bdelete\\w*\\s*\\("),
            Pattern.compile("\\.\\s*merge\\s*\\("));

    private Scan() {}

    static List<String> violations(String fileName, String source) {
      if (PURGE_FILES.contains(fileName)) {
        return List.of();
      }
      String text = flatten(source);
      List<String> violations = new ArrayList<>();
      for (Pattern pattern : SQL) {
        if (pattern.matcher(text).find()) {
          violations.add("SQL or JPQL that changes the audit table: " + pattern);
        }
      }
      boolean namesTheAuditTypes =
          text.contains("idmsauditrepository") || text.contains("idmsauditrecord");
      if (namesTheAuditTypes) {
        for (Pattern pattern : CALLS) {
          if (pattern.matcher(text).find()) {
            violations.add(
                "a delete, merge or modifying query in a file about audit rows: " + pattern);
          }
        }
      }
      return violations;
    }

    /**
     * Comments removed, split string literals joined, spaces collapsed, lower case: the text a
     * statement reads as, wherever the author broke it.
     */
    static String flatten(String source) {
      return source
          .replaceAll("(?s)/\\*.*?\\*/", " ")
          .replaceAll("//[^\\n]*", " ")
          .replaceAll("\"\\s*\\+\\s*\"", "")
          .replaceAll("\\\\n", " ")
          .replaceAll("\\s+", " ")
          .toLowerCase(Locale.ROOT);
    }
  }

  // ---- the scheduler ---------------------------------------------------------------------------

  @Test
  @DisplayName(
      "ID-AC-051: the main application.yml gives the scheduler two threads, so a purge cannot delay the webhook relay")
  void theSchedulerHasTwoThreads() {
    TaskSchedulingProperties scheduling =
        MainApplicationYaml.binder()
            .bind("spring.task.scheduling", TaskSchedulingProperties.class)
            .orElseGet(TaskSchedulingProperties::new);

    assertThat(scheduling.getPool().getSize())
        .as(
            "spring.task.scheduling.pool.size in src/main/resources/application.yml: Spring Boot's"
                + " default is 1, which would make a long purge run delay the webhook relay")
        .isEqualTo(2);
  }

  @Test
  @DisplayName(
      "ID-AC-051: without that setting Boot's scheduler has one thread, so the check above can fail")
  void withoutTheSettingTheSchedulerHasOneThread() {
    assertThat(new TaskSchedulingProperties().getPool().getSize()).isEqualTo(1);
  }
}
