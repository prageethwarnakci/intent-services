package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader;
import com.intentplatform.intentdefinitionms.functional.support.AuditRowReader.Row;
import com.intentplatform.intentdefinitionms.functional.support.PlatformBindingFunctionalTestBase;
import java.time.Duration;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The evaluated key of a group decision on a wildcard match (ID-AC-122 (b); ID MS Design Brief
 * section 7.7, {@code specKey}): a decision that the wildcard of a bound platform entry allowed
 * holds {@code *}, a decision that a listed key allowed holds that key, and the success record of a
 * state change keeps the key of the changed row. The application runs under {@code enforce} with
 * the rules of {@link PlatformBindingFunctionalTestBase}.
 */
class AuditWildcardKeyFunctionalTest extends PlatformBindingFunctionalTestBase {

  /** An expectation that names the exact policy version of the running rules file. */
  private static AuditRowReader.Expect expect(String operation) {
    return AuditRowReader.expect(operation).decidedUnder(rulesSha256("enforce"));
  }

  private static final String BY_ID = SPEC_BASE + "/{id}";
  private static final String BY_DRAFT_ID = SPEC_BASE + "/draft/{draftId}";

  @DynamicPropertySource
  static void rulesFile(DynamicPropertyRegistry registry) {
    registerRules(registry, "enforce");
  }

  @Autowired private JdbcTemplate jdbc;

  private Row onlyRow(Reply reply) {
    AuditRowReader reader = new AuditRowReader(jdbc);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(20))
        .until(() -> !reader.ofCorrelation(reply.correlationId()).isEmpty());
    return reader.onlyOfCorrelation(reply.correlationId());
  }

  /** What a decision of the bound platform token holds, with {@code storedKey} as its key. */
  private static AuditRowReader.Expect platformDecision(String operation, String storedKey) {
    return expect(operation)
        .specKey(storedKey)
        .caller(PLATFORM_PEER)
        .group(PLATFORM_GROUP, "busops", "busops", PLATFORM_PEER)
        .decision("ALLOW", "platform");
  }

  @Test
  @DisplayName("ID-AC-122 (b): a read the wildcard allowed records * as the evaluated key")
  void aWildcardMatchRecordsStar() {
    Seeded active = seedActive(uniqueKey("wildcard-read"), markerName("wildcard-read"));

    Reply byId =
        get(SPEC_BASE + "/" + active.specId(), Request.with(boundToken()).group(PLATFORM_GROUP));
    Reply byDraftId =
        get(
            SPEC_BASE + "/draft/" + active.draftId(),
            Request.with(boundToken()).group(PLATFORM_GROUP));

    assertThat(byId.status()).as(byId.shortBody()).isEqualTo(200);
    assertThat(byDraftId.status()).as(byDraftId.shortBody()).isEqualTo(200);
    platformDecision("GET " + BY_ID, "*")
        .resourceId(active.specId())
        .result("SUCCESS", null)
        .matches(onlyRow(byId));
    platformDecision("GET " + BY_DRAFT_ID, "*")
        .resourceId(active.draftId())
        .result("SUCCESS", null)
        .matches(onlyRow(byDraftId));
  }

  @Test
  @DisplayName(
      "ID-AC-122 (b): a create the wildcard allowed and a later rule refused records * as the evaluated key")
  void aRefusedCreateAfterAWildcardMatchRecordsStar() {
    Reply refused =
        post(
            SPEC_BASE,
            Request.with(boundToken())
                .group(PLATFORM_GROUP)
                .body("{\"specKey\": \"" + "w".repeat(300) + "\", \"name\": \"Never Made\"}"));

    assertThat(refused.status()).as(refused.shortBody()).isEqualTo(422);
    platformDecision("CREATE_SPECIFICATION", "*")
        .result("FAILURE", "SPEC_KEY_TOO_LONG")
        .matches(onlyRow(refused));
  }

  @Test
  @DisplayName(
      "ID-AC-122 (b): the success record of a create the wildcard allowed keeps the key of the changed row")
  void theSuccessRecordKeepsTheChangedRowKey() {
    String key = uniqueKey("wildcard-create");

    Reply created =
        post(
            SPEC_BASE,
            Request.with(boundToken())
                .group(PLATFORM_GROUP)
                .body("{\"specKey\": \"" + key + "\", \"name\": \"Wildcard Create\"}"));

    assertThat(created.status()).as(created.shortBody()).isEqualTo(201);
    platformDecision("CREATE_SPECIFICATION", key)
        .resourceId(json(created).path("draftId").asText())
        .statuses(null, "DRAFT")
        .result("SUCCESS", "SPECIFICATION_CREATED")
        .matches(onlyRow(created));
  }

  @Test
  @DisplayName("ID-AC-122 (b): a read a listed key allowed records that key (control)")
  void aListedKeyMatchRecordsTheRowKey() {
    Seeded draft = seedDraft(ORDINARY_KEY, markerName("wildcard-listed"));

    Reply read =
        get(
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(personToken()).group(ORDINARY_GROUP));

    assertThat(read.status()).as(read.shortBody()).isEqualTo(200);
    expect("GET " + BY_DRAFT_ID)
        .resourceId(draft.draftId())
        .specKey(ORDINARY_KEY)
        .caller(PERSON)
        .result("SUCCESS", null)
        .group(ORDINARY_GROUP, "busops", "busops", null)
        .decision("ALLOW", "group")
        .matches(onlyRow(read));
  }

  @Test
  @DisplayName(
      "ID-AC-011: derived roles and grant source are null when a platform group is not bound to the token")
  void derivedRolesAndGrantSourceAreNullForAPlatformGroupNotBound() {
    Reply refused = list(Request.with(personToken()).group(PLATFORM_GROUP));

    assertSecurityErrorResponse(refused, 403, "FORBIDDEN", "GROUP_NOT_AUTHORIZED");
    expect("GET " + SPEC_BASE)
        .caller(PERSON)
        .result("FAILURE", "GROUP_NOT_AUTHORIZED")
        .group(PLATFORM_GROUP, null, "busops", null)
        .decision("DENY", null)
        .matches(onlyRow(refused));
  }

  @Test
  @DisplayName("ID-AC-122 (b): a list the wildcard serves evaluates no key (control)")
  void aWildcardListRecordsNoKey() {
    Reply listed =
        get(
            listPath(markerName("wildcard-list")),
            Request.with(boundToken()).group(PLATFORM_GROUP));

    assertThat(listed.status()).as(listed.shortBody()).isEqualTo(200);
    platformDecision("GET " + SPEC_BASE, null).result("SUCCESS", null).matches(onlyRow(listed));
  }
}
