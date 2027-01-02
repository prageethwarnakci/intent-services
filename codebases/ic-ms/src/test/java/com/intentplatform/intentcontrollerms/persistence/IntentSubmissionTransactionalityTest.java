package com.intentplatform.intentcontrollerms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.intentplatform.intentcontrollerms.client.ActiveSpecificationLookupResult;
import com.intentplatform.intentcontrollerms.client.IdMsSpecificationLookupClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Proves the transactional-atomicity requirement from ic-ms/ic_ms_specification.md section 4.4 and
 * the design brief section 22.6: the admitted Intent/IntentVersion projection and the internal
 * event outbox write must commit or roll back together. A failure writing the outbox row must not
 * leave a persisted Intent/IntentVersion behind with no corresponding event.
 */
@SpringBootTest(
    classes = com.intentplatform.intentcontrollerms.IntentControllerApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:icsubmissiontx;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSubmissionTransactionalityTest {

  private static final String SPEC_ID = "ispec-hss-001";
  private static final String EXPRESSION_IRI =
      "https://ime.example.com.au/tio/hospital-surgical-slice/v1.0";

  @Autowired private IntentSubmissionService service;
  @Autowired private IntentRecordRepository intentRepository;
  @Autowired private IntentVersionRecordRepository versionRepository;
  @Autowired private ObjectMapper objectMapper;
  @MockitoBean private IdMsSpecificationLookupClient idMsSpecificationLookupClient;
  @MockitoBean private InternalEventOutboxRecordRepository internalEventOutboxRepository;

  private ObjectNode admissionRequest() {
    ObjectNode request = objectMapper.createObjectNode();
    request.put("name", "Sydney Hospital Surgical Connection Intent");
    request.put("submit", true);
    ObjectNode intentSpecification = objectMapper.createObjectNode();
    intentSpecification.put("id", SPEC_ID);
    request.set("intentSpecification", intentSpecification);
    ObjectNode expression = objectMapper.createObjectNode();
    expression.put("iri", EXPRESSION_IRI);
    ObjectNode expressionValue = objectMapper.createObjectNode();
    expressionValue.set("context", objectMapper.createObjectNode());
    expression.set("expressionValue", expressionValue);
    request.set("expression", expression);
    return request;
  }

  @Test
  void outboxWriteFailureRollsBackTheAdmittedIntentAndVersion() {
    when(idMsSpecificationLookupClient.lookupActiveSpecification(SPEC_ID))
        .thenReturn(new ActiveSpecificationLookupResult(SPEC_ID, "1.20", "ACTIVE", EXPRESSION_IRI));
    when(internalEventOutboxRepository.save(any()))
        .thenThrow(new RuntimeException("simulated outbox write failure"));

    assertThatThrownBy(() -> service.createIntent(admissionRequest()))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("simulated outbox write failure");

    assertThat(intentRepository.count()).isZero();
    assertThat(versionRepository.count()).isZero();
  }
}
