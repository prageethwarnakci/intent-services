package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.intentplatform.intentdefinitionms.authorization.GroupDecision;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import com.intentplatform.intentdefinitionms.functional.support.FaultyAuditInsertTrigger;
import com.intentplatform.intentdefinitionms.functional.support.FaultyAuditInsertTrigger.Fault;
import com.intentplatform.intentdefinitionms.functional.support.GroupFunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.NaasFixtures;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditService;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.SpecificationLifecycleStatus;
import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * The line of a lost audit record carries each field of the record in full (OpenSpec change {@code
 * chore-1441-audit-write-failure}, review round 2, finding R2-2; ID MS specification 3.18 "A failed
 * write": the line carries every field of the lost record so the record can be rebuilt from the
 * log; ID-AC-122 (d): the caller identity is stored whole).
 *
 * <p>The columns are wider than the 128 characters of a path value: {@code spec_key}, {@code
 * derived_roles} and {@code token_roles} hold 256, {@code peer_identity} 512, {@code group_id} 128,
 * {@code version} 64, and {@code caller_identity} has no bound. A record whose fields fill their
 * columns is lost, for each of the three kinds, and its {@code ERROR} line must hold each value
 * whole. A space or {@code =} inside a value is replaced by {@code _} (it stays replaced, so the
 * line keeps one {@code key=value} pair per token and no value can forge a pair); nothing else is
 * cut.
 *
 * <p>The fault is the trigger of {@link FaultyAuditInsertTrigger} on a database of its own. The
 * records are written by calling the audit service, the success record inside a transaction as the
 * lifecycle service does (as {@link AuditInsertWritesEveryEntityColumnFunctionalTest} does), the
 * decision and failure records as the request ends.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AuditLostRecordCarriesFullFieldsFunctionalTest extends GroupFunctionalTestBase {

  private static final Fixture FIXTURE = Fixture.ROLES_OFF;
  private static final String DATABASE = "idms-audit-lost-record-full-fields";
  private static final String URL =
      "jdbc:h2:mem:" + DATABASE + ";MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1";
  private static final String TRIGGER = "fail_audit_insert";
  private static final String PREFIX = "audit persistence failed ";

  private static final String SPEC_KEY = filler("spec-key-", 256);
  private static final String VERSION = filler("v", 64);
  private static final String GROUP_ID = filler("g", 128);
  private static final String DERIVED_ROLE = filler("derived-", 256);
  private static final String TOKEN_ROLE = filler("token-", 256);
  // A space and an = in the values: replaced by _ in the line. The space is followed by a forged
  // pair, which must not become one.
  private static final String CALLER = filler("caller x=y resourceId=forged result=SUCCESS ", 300);
  private static final String PEER = filler("peer a=b correlationId=forged ", 512);

  @Autowired private IdMsAuditService auditService;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbc;

  @DynamicPropertySource
  static void application(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add("spring.datasource.url", () -> URL);
  }

  @AfterAll
  static void dropTheDatabase() {
    try (Connection connection = DriverManager.getConnection(URL, "sa", "");
        Statement statement = connection.createStatement()) {
      statement.execute("SHUTDOWN");
    } catch (SQLException e) {
      throw new IllegalStateException("could not drop the private database", e);
    }
  }

  @BeforeEach
  void refuseEveryAuditRow() {
    FaultyAuditInsertTrigger.disarm();
    jdbc.execute("drop trigger if exists " + TRIGGER);
    jdbc.execute(
        "create trigger "
            + TRIGGER
            + " before insert on id_ms_audit for each row call \""
            + FaultyAuditInsertTrigger.class.getName()
            + "\"");
    FaultyAuditInsertTrigger.arm(Fault.REFUSE_INSERT, URL);
  }

  @AfterEach
  void leaveHealthy() {
    FaultyAuditInsertTrigger.disarm();
    jdbc.execute("drop trigger if exists " + TRIGGER);
    RequestContextHolder.resetRequestAttributes();
    SecurityContextHolder.clearContext();
    MDC.remove(CorrelationIdFilter.MDC_KEY);
  }

  /**
   * {@code prefix} repeated and then cut at {@code length}, with a changing tail so a cut shows.
   */
  private static String filler(String prefix, int length) {
    StringBuilder text = new StringBuilder(prefix);
    int i = 0;
    while (text.length() < length) {
      text.append(i++ % 10);
    }
    return text.substring(0, length);
  }

  /** A value as the line carries it: a space and an {@code =} are replaced, nothing is cut. */
  private static String inTheLine(String value) {
    return value.replace(' ', '_').replace('=', '_');
  }

  private static GroupDecision decision() {
    return new GroupDecision(
        GROUP_ID,
        Set.of(DERIVED_ROLE),
        Set.of(TOKEN_ROLE),
        PEER,
        "ALLOW",
        "group",
        "policy-full",
        null,
        SPEC_KEY,
        null);
  }

  /** A request carrying the decision, a caller and a correlation identifier, all in place. */
  private MockHttpServletRequest requestOf(String method, String path, String correlationId) {
    MockHttpServletRequest request = new MockHttpServletRequest(method, path);
    request.setAttribute(GroupDecision.REQUEST_ATTRIBUTE, decision());
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    SecurityContextHolder.getContext()
        .setAuthentication(new UsernamePasswordAuthenticationToken(CALLER, "n/a", Set.of()));
    MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
    return request;
  }

  private ILoggingEvent theLostLine(String correlationId, String record) {
    List<ILoggingEvent> lines =
        logs.events("IdMsAuditService", Level.ERROR).stream()
            .filter(event -> event.getFormattedMessage().startsWith(PREFIX.trim()))
            .filter(event -> event.getFormattedMessage().contains("correlationId=" + correlationId))
            .toList();
    assertThat(lines).as("the one lost-record line of %s", correlationId).hasSize(1);
    assertThat(
            lines.get(0).getKeyValuePairs().stream()
                .anyMatch(pair -> "record".equals(pair.key) && record.equals(pair.value)))
        .as("the record kind of the line is %s", record)
        .isTrue();
    return lines.get(0);
  }

  /** The pairs of the line; a value holds no space and no {@code =}, so no pair can be forged. */
  private static Map<String, String> pairsOf(String message) {
    assertThat(message).startsWith(PREFIX);
    Map<String, String> pairs = new LinkedHashMap<>();
    List<String> keys = new ArrayList<>();
    for (String token : message.substring(PREFIX.length()).split(" ", -1)) {
      int equals = token.indexOf('=');
      assertThat(equals).as("token %s of the line", token).isPositive();
      assertThat(token.indexOf('=', equals + 1))
          .as("one = per pair, so no value holds one: token of %s", message)
          .isEqualTo(-1);
      keys.add(token.substring(0, equals));
      pairs.put(token.substring(0, equals), token.substring(equals + 1));
    }
    assertThat(keys).as("each key once, so no forged pair in %s", message).doesNotHaveDuplicates();
    return pairs;
  }

  private static void assertEveryFieldWhole(String message, boolean hasVersion) {
    Map<String, String> pairs = pairsOf(message);
    // Soft, so one run names every field that is cut.
    org.assertj.core.api.SoftAssertions.assertSoftly(
        softly -> {
          softly.assertThat(pairs).containsEntry("specKey", inTheLine(SPEC_KEY));
          softly.assertThat(pairs).containsEntry("callerIdentity", inTheLine(CALLER));
          softly.assertThat(pairs).containsEntry("peerIdentity", inTheLine(PEER));
          softly.assertThat(pairs).containsEntry("derivedRoles", inTheLine(DERIVED_ROLE));
          softly.assertThat(pairs).containsEntry("tokenRoles", inTheLine(TOKEN_ROLE));
          softly.assertThat(pairs).containsEntry("groupId", GROUP_ID);
          if (hasVersion) {
            softly.assertThat(pairs).containsEntry("version", VERSION);
          }
        });
  }

  @Test
  @DisplayName("R2-2: the line of a lost success record carries every full-width field whole")
  void aLostSuccessRecordCarriesEveryFieldWhole() {
    String correlationId = "full-success-" + UUID.randomUUID();
    requestOf("PUT", SPEC_BASE + "/draft/full", correlationId);
    IntentSpecificationRecord spec =
        new IntentSpecificationRecord(
            "full-spec-id",
            SPEC_KEY,
            "full-draft-id",
            VERSION,
            SpecificationLifecycleStatus.ACTIVE,
            "full-lineage",
            "full-etag",
            "{}",
            Instant.now(),
            null,
            NaasFixtures.naasIdFor(SPEC_KEY),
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

    assertEveryFieldWhole(theLostLine(correlationId, "success").getFormattedMessage(), true);
  }

  @Test
  @DisplayName("R2-2: the line of a lost decision record carries every full-width field whole")
  void aLostDecisionRecordCarriesEveryFieldWhole() {
    String correlationId = "full-decision-" + UUID.randomUUID();
    MockHttpServletRequest request = requestOf("GET", SPEC_BASE, correlationId);

    auditService.completeDecision(request, 200);

    assertEveryFieldWhole(theLostLine(correlationId, "decision").getFormattedMessage(), false);
  }

  @Test
  @DisplayName("R2-2: the line of a lost failure record carries every full-width field whole")
  void aLostFailureRecordCarriesEveryFieldWhole() {
    String correlationId = "full-failure-" + UUID.randomUUID();
    MockHttpServletRequest request = requestOf("POST", SPEC_BASE, correlationId);

    auditService.completeDecision(request, 422);

    assertEveryFieldWhole(theLostLine(correlationId, "failure").getFormattedMessage(), false);
  }
}
