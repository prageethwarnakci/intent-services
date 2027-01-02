package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FixtureHostnameResolution;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestBase;
import com.intentplatform.intentdefinitionms.functional.support.FunctionalTestJwtSupport;
import com.intentplatform.intentdefinitionms.persistence.CallbackUrlValidator;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.convention.TestBean;

/**
 * An audit row outlives the resource it describes (ID-AC-064; ID MS Specification section 3.18, "No
 * foreign key"). A DRAFT candidate and a hub subscription each get audit rows; when both are
 * deleted the deletes succeed and every earlier row, and the delete record, is still stored. The
 * rows are found by their resource id straight from the table, so the tests do not depend on the
 * page of a list or on the other rows of the shared database.
 */
class AuditRowsOutliveTheirResourceFunctionalTest extends FunctionalTestBase {

  private static final String SPEC_BASE = "/intentManagement/v5/intentSpecification";
  private static final String HUB_BASE = SPEC_BASE + "/hub";

  @TestBean(methodName = FixtureHostnameResolution.FACTORY_METHOD)
  private CallbackUrlValidator.HostnameResolver hostnameResolver;

  @Autowired private DataSource dataSource;

  /** The operations of the audit rows about one resource, oldest first. */
  private List<String> operationsOf(String resourceId) {
    return naasFixtureJdbc.queryForList(
        "select operation from id_ms_audit where resource_id = ? order by audit_timestamp,"
            + " audit_id",
        String.class,
        resourceId);
  }

  private List<String> auditIdsOf(String resourceId) {
    return naasFixtureJdbc.queryForList(
        "select audit_id from id_ms_audit where resource_id = ? order by audit_id",
        String.class,
        resourceId);
  }

  @Test
  @DisplayName("ID-AC-064: the audit rows of a deleted DRAFT are still stored")
  void theAuditRowsOfADeletedDraftAreStillStored() {
    String token = FunctionalTestJwtSupport.devopsToken();
    CreatedDraft draft = createDraft(token, "audit-outlives-draft");
    List<String> before = auditIdsOf(draft.draftId());
    assertThat(operationsOf(draft.draftId())).contains("CREATE_SPECIFICATION");

    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(SPEC_BASE + "/draft/" + draft.draftId()),
            HttpMethod.DELETE,
            withAuthAndIfMatch(token, draft.etag()),
            String.class);
    assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    assertThat(
            naasFixtureJdbc.queryForObject(
                "select count(*) from intent_specification where draft_id = ?",
                Integer.class,
                draft.draftId()))
        .as("the draft itself is gone")
        .isZero();

    List<String> after = auditIdsOf(draft.draftId());
    assertThat(after).as("every earlier row is still stored").containsAll(before);
    assertThat(operationsOf(draft.draftId()))
        .as("the create record and the delete record")
        .contains("CREATE_SPECIFICATION", "DELETE_DRAFT_SPECIFICATION");
    assertThat(after).hasSize(before.size() + 1);
  }

  @Test
  @DisplayName("ID-AC-064: the audit rows of a deleted hub subscription are still stored")
  void theAuditRowsOfADeletedHubSubscriptionAreStillStored() {
    String token = FunctionalTestJwtSupport.hubopsToken();
    ResponseEntity<String> created =
        restTemplate.exchange(
            url(HUB_BASE),
            HttpMethod.POST,
            withAuth(
                token,
                "{\"callback\": \"https://ime.example.com/listener/audit-outlives-hub\","
                    + " \"query\": \"\"}"),
            String.class);
    assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
    String subscriptionId = readTree(created.getBody()).path("id").asText();
    List<String> before = auditIdsOf(subscriptionId);
    assertThat(operationsOf(subscriptionId)).containsExactly("CREATE_HUB_SUBSCRIPTION");

    ResponseEntity<String> deleted =
        restTemplate.exchange(
            url(HUB_BASE + "/" + subscriptionId),
            HttpMethod.DELETE,
            withAuthAndIfMatch(token, created.getHeaders().getETag()),
            String.class);
    assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

    List<String> after = auditIdsOf(subscriptionId);
    assertThat(after).as("every earlier row is still stored").containsAll(before);
    assertThat(operationsOf(subscriptionId))
        .containsExactly("CREATE_HUB_SUBSCRIPTION", "DELETE_HUB_SUBSCRIPTION");
  }

  @Test
  @DisplayName("ID-AC-064: no foreign key points the audit table at any table")
  void noForeignKeyPointsTheAuditTableAtAnyTable() throws SQLException {
    try (Connection connection = dataSource.getConnection()) {
      List<String> keys = new ArrayList<>();
      boolean tableFound = false;
      for (String name : new String[] {"id_ms_audit", "ID_MS_AUDIT"}) {
        try (ResultSet columns = connection.getMetaData().getColumns(null, null, name, "%")) {
          tableFound |= columns.next();
        }
        try (ResultSet imported = connection.getMetaData().getImportedKeys(null, null, name)) {
          while (imported.next()) {
            keys.add(
                imported.getString("FKCOLUMN_NAME") + "->" + imported.getString("PKTABLE_NAME"));
          }
        }
      }
      assertThat(tableFound).as("the audit table is found in the schema").isTrue();
      assertThat(keys).as("foreign keys of the audit table").isEmpty();
    }
  }
}
