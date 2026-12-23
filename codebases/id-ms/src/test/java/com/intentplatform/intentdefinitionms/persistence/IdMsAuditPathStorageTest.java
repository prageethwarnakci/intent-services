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
 * The {@code operation} and {@code resource_id} of the audit record of an unknown route are cut at
 * the 128-character column length and have every character outside printable ASCII replaced by
 * {@code ?} (hardening pass of issue 652; capability {@code id-ms-log-request-path-hygiene}, the
 * scenario "Responses and audit records are unchanged"). The cut alone is also covered over real
 * HTTP by {@code GroupAuditPathBoundsContract}. Nothing there stores a control character, because a
 * servlet container passes percent-encoded characters on encoded and refuses raw ones, so these
 * cases build the request by hand and give it to the audit service. The rule is shared with the
 * request path in two log lines, so these guards must pass before and after that sharing.
 */
@SpringBootTest
class IdMsAuditPathStorageTest {

  private static final int COLUMN = 128;
  private static final String UNKNOWN = "/unknown-route/";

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
  void controlAndNonAsciiCharactersOfAnUnknownRouteAreStoredAsQuestionMarks() {
    // A line feed, a carriage return, a NUL and a character outside ASCII between printable ones.
    MockHttpServletRequest request = new MockHttpServletRequest("GET", UNKNOWN + "a\nb\rc\0dée");

    auditService.recordFailure(request, "ROUTE_NOT_FOUND");

    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation()).isEqualTo("GET " + UNKNOWN + "a?b?c?d?e");
              assertThat(record.getResourceId()).isEqualTo("a?b?c?d?e");
              assertThat(record.getResult()).isEqualTo("FAILURE");
              assertThat(record.getReasonCode()).isEqualTo("ROUTE_NOT_FOUND");
            });
  }

  @Test
  void aLongUnknownRouteWithControlCharactersIsStoredCutAt128AndCleaned() {
    String segment = "x".repeat(80) + "\n" + "y".repeat(300) + "\r" + "z".repeat(50);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", UNKNOWN + segment);

    auditService.recordFailure(request, "ROUTE_NOT_FOUND");

    String cleanedSegment = "x".repeat(80) + "?" + "y".repeat(300) + "?" + "z".repeat(50);
    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation())
                  .hasSize(COLUMN)
                  .isEqualTo(("GET " + UNKNOWN + cleanedSegment).substring(0, COLUMN));
              assertThat(record.getResourceId())
                  .hasSize(COLUMN)
                  .isEqualTo(cleanedSegment.substring(0, COLUMN));
            });
  }

  @Test
  void anUnknownRouteOfPrintableCharactersWithinTheColumnIsStoredAsSent() {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", UNKNOWN + "a b=c");

    auditService.recordFailure(request, "ROUTE_NOT_FOUND");

    assertThat(storedRows())
        .singleElement()
        .satisfies(
            record -> {
              assertThat(record.getOperation()).isEqualTo("GET " + UNKNOWN + "a b=c");
              assertThat(record.getResourceId()).isEqualTo("a b=c");
            });
  }

  private List<IdMsAuditRecord> storedRows() {
    return auditRepository.findAll().stream()
        .filter(record -> correlationId.equals(record.getCorrelationId()))
        .toList();
  }
}
