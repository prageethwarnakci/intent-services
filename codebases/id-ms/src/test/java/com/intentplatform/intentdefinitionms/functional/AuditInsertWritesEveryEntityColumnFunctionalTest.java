package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection;
import com.intentplatform.intentdefinitionms.functional.support.GroupFailureInjection.Stage;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import jakarta.persistence.Column;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The plain JDBC insert of a success record writes every column the entity maps (OpenSpec change
 * {@code chore-1441-audit-write-failure}, task 2.6; design decision 1 and the risk "the JDBC insert
 * duplicates the column list of the entity"). A new column on {@link IdMsAuditRecord} that the
 * insert does not write makes the test fail, because the row would hold {@code null} where the
 * entity holds a value.
 *
 * <p>The service is called inside a transaction, as the lifecycle service does, with a request that
 * carries a group decision (so the seven group columns have values) and a caller, so that every
 * column has a value to be written. The audit repository is made to refuse every write ({@link
 * Stage#AUDIT_WRITE}): a row can exist only when the service wrote it through the plain JDBC path
 * of the transaction, not through the repository. Before the change the service uses the
 * repository, so the test fails because no row exists. H2 in PostgreSQL mode.
 */
@Import(GroupFailureInjection.Config.class)
class AuditInsertWritesEveryEntityColumnFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_OFF;

  @Autowired private IdMsAuditService auditService;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbc;

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
  }

  @AfterEach
  void cleanUp() {
    GroupFailureInjection.disarm();
    RequestContextHolder.resetRequestAttributes();
    SecurityContextHolder.clearContext();
    MDC.remove(CorrelationIdFilter.MDC_KEY);
  }

  /** The column names the entity maps, read from its {@code @Column} annotations. */
  private static Set<String> entityColumns() {
    Set<String> columns = new TreeSet<>();
    for (Field field : IdMsAuditRecord.class.getDeclaredFields()) {
      Column column = field.getAnnotation(Column.class);
      if (column != null) {
        columns.add(column.name());
      }
    }
    return columns;
  }

  private Set<String> tableColumns() {
    return jdbc.execute(
        (java.sql.Connection connection) -> {
          Set<String> columns = new TreeSet<>();
          try (java.sql.ResultSet result =
              connection.getMetaData().getColumns(null, null, "id_ms_audit", null)) {
            while (result.next()) {
              columns.add(result.getString("COLUMN_NAME").toLowerCase(java.util.Locale.ROOT));
            }
          }
          return columns;
        });
  }

  @Test
  @DisplayName("The entity maps exactly the columns of the audit table (guard)")
  void theEntityMapsExactlyTheColumnsOfTheAuditTable() {
    assertThat(entityColumns()).containsExactlyInAnyOrderElementsOf(tableColumns());
  }

  @Test
  @DisplayName("The JDBC insert of a success record writes every column the entity maps")
  void theJdbcInsertWritesEveryColumnTheEntityMaps() {
    String correlationId = "columns-" + UUID.randomUUID();
    GroupFailureInjection.arm(Stage.AUDIT_WRITE);
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", SPEC_BASE + "/draft/columns");
    request.setAttribute(
        GroupDecision.REQUEST_ATTRIBUTE,
        new GroupDecision(
            "g2",
            Set.of("devops"),
            Set.of("devops"),
            "gateway-peer",
            "ALLOW",
            "group",
            "policy-columns",
            null,
            "columns-key",
            null));
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    SecurityContextHolder.getContext()
        .setAuthentication(
            new UsernamePasswordAuthenticationToken("columns-caller", "n/a", Set.of()));
    MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
    IntentSpecificationRecord spec =
        new IntentSpecificationRecord(
            "columns-spec-id",
            "columns-key",
            "columns-draft-id",
            "1.0.0",
            SpecificationLifecycleStatus.ACTIVE,
            "columns-lineage",
            "columns-etag",
            "{}",
            Instant.now(),
            null,
            NaasFixtures.naasIdFor("columns-key"),
            BigInteger.ONE);

    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status ->
                auditService.recordSpecificationSuccess(
                    "ACTIVATE_SPECIFICATION",
                    spec,
                    SpecificationLifecycleStatus.DRAFT.name(),
                    SpecificationLifecycleStatus.ACTIVE.name(),
                    "SPECIFICATION_ACTIVATED"));

    var rows =
        jdbc.queryForList("select * from id_ms_audit where correlation_id = ?", correlationId);
    assertThat(rows)
        .as(
            "the row of the transaction: the repository refuses every write, so only the plain JDBC"
                + " insert of the service can have written it")
        .hasSize(1);
    Map<String, Object> row = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    row.putAll(rows.get(0));
    Set<String> filled = new TreeSet<>();
    row.forEach(
        (column, value) -> {
          if (value != null) {
            filled.add(column.toLowerCase(java.util.Locale.ROOT));
          }
        });
    assertThat(filled)
        .as("columns the insert filled, with every column of the entity given a value")
        .containsExactlyInAnyOrderElementsOf(entityColumns());
    assertThat(row.get("service")).isEqualTo("intent-definition-ms");
    assertThat(row.get("audit_id")).asString().hasSize(36);
    assertThat(row.get("audit_timestamp")).isNotNull();
    assertThat(Arrays.asList(row.get("group_id"), row.get("decision"), row.get("policy_version")))
        .containsExactly("g2", "ALLOW", "policy-columns");
  }
}
