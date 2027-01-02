package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.web.CorrelationIdFilter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * The {@code operation} and {@code resource_id} of an audit record are cut at the 128-character
 * column length and have every character outside printable ASCII replaced by {@code ?} (hardening
 * pass of issue 652; capability {@code id-ms-log-request-path-hygiene}, the scenario "Responses and
 * audit records are unchanged"; ID-AC-122 (d), (e)). An identifier reaches {@code resource_id} only
 * from a matched route, so the cleaning is shown on the identifier of a draft route; a request no
 * route matches stores the method and {@code unmatched} and no resource (ID-AC-122 (c), (f)). The
 * cut is also covered over real HTTP by {@code GroupAuditPathBoundsContract}. Nothing there stores
 * a control character, because a servlet container passes percent-encoded characters on encoded and
 * refuses raw ones, so these cases build the request by hand and give it to the audit service,
 * before any route is served, as a record of the group check is written. The rule is shared with
 * the request path in two log lines, so these guards must pass before and after that sharing.
 */
@SpringBootTest
class IdMsAuditPathStorageTest {

  private static final int COLUMN = 128;
  private static final String UNKNOWN = "/unknown-route/";
  private static final String DRAFT_ROUTE = "/intentManagement/v5/intentSpecification/draft/";
  private static final String DRAFT_OPERATION =
      "GET /intentManagement/v5/intentSpecification/draft/{draftId}";

  @Autowired private IdMsAuditService auditService;

  @Autowired private IdMsAuditRepository auditRepository;

  private String correlationId;

  @BeforeEach
  void setCorrelationId() {
    correlationId = "corr-audit-path-" + UUID.randomUUID();
    MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
  }

  @AfterEach
  void clearCorrelationId() {
    MDC.remove(CorrelationIdFilter.MDC_KEY);
  }

  @Test
  void controlAndNonAsciiCharactersOfARouteIdentifierAreStoredAsQuestionMarks() {
    // A line feed, a carriage return, a NUL and a character outside ASCII between printable ones.
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", DRAFT_ROUTE + "a\nb\rc\0dée");

    auditService.recordFailure(request, "INTENT_SPECIFICATION_NOT_FOUND");

    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation()).isEqualTo(DRAFT_OPERATION);
              assertThat(record.getResourceId()).isEqualTo("a?b?c?d?e");
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("INTENT_SPECIFICATION_NOT_FOUND");
            });
  }

  @Test
  void controlAndNonAsciiCharactersOfAnUnknownRouteAreNotStored() {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", UNKNOWN + "a\nb\rc\0dée");

    auditService.recordFailure(request, "ROUTE_NOT_FOUND");

    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation()).isEqualTo("GET unmatched");
              assertThat(record.getResourceId()).isNull();
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("ROUTE_NOT_FOUND");
            });
  }

  @Test
  void aLongRouteIdentifierWithControlCharactersIsStoredCutAt128AndCleaned() {
    String segment = "x".repeat(80) + "\n" + "y".repeat(300) + "\r" + "z".repeat(50);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", DRAFT_ROUTE + segment);

    auditService.recordFailure(request, "INTENT_SPECIFICATION_NOT_FOUND");

    String cleanedSegment = "x".repeat(80) + "?" + "y".repeat(300) + "?" + "z".repeat(50);
    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation()).isEqualTo(DRAFT_OPERATION);
              assertThat(record.getResourceId())
                  .hasSize(COLUMN)
                  .isEqualTo(cleanedSegment.substring(0, COLUMN));
            });
  }

  @Test
  void aLongMethodOfAnUnknownRouteIsCutSoTheUnmatchedMarkerSurvivesAndIsCleaned() {
    // The method is the one part of the operation of an unknown route the caller chooses.
    String method = "M".repeat(80) + "\u00e9" + "N".repeat(100);
    MockHttpServletRequest request = new MockHttpServletRequest(method, UNKNOWN + "a");

    auditService.recordFailure(request, "ROUTE_NOT_FOUND");

    String keptMethod =
        ("M".repeat(80) + "?" + "N".repeat(100)).substring(0, COLUMN - " unmatched".length());
    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation())
                  .hasSizeLessThanOrEqualTo(COLUMN)
                  .endsWith(" unmatched")
                  .isEqualTo(keptMethod + " unmatched");
              assertThat(record.getResourceId()).isNull();
            });
  }

  @Test
  void aLongMethodOnAMatchedRouteIsCutSoTheRouteTemplateSurvives() {
    String method = "M".repeat(300);
    MockHttpServletRequest request = new MockHttpServletRequest(method, DRAFT_ROUTE + "abc");

    auditService.recordFailure(request, "INTENT_SPECIFICATION_NOT_FOUND");

    String template = DRAFT_OPERATION.substring("GET ".length());
    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record ->
                assertThat(record.getOperation())
                    .hasSizeLessThanOrEqualTo(COLUMN)
                    .endsWith(" " + template)
                    .startsWith("MMMM"));
  }

  @Test
  void aRouteIdentifierOfPrintableCharactersWithinTheColumnIsStoredAsSent() {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", DRAFT_ROUTE + "a b=c");

    auditService.recordFailure(request, "INTENT_SPECIFICATION_NOT_FOUND");

    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation()).isEqualTo(DRAFT_OPERATION);
              assertThat(record.getResourceId()).isEqualTo("a b=c");
            });
  }

  private List<IdMsAuditRecord> storedRows() {
    return auditRepository.findAll().stream()
        .filter(record -> correlationId.equals(record.getCorrelationId()))
        .toList();
  }
}
