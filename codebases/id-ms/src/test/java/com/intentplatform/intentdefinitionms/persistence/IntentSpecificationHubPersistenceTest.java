package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

@SpringBootTest(
    classes = com.intentplatform.intentdefinitionms.IntentDefinitionApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:idms-hub;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IntentSpecificationHubPersistenceTest {

  @Autowired private JdbcTemplate jdbcTemplate;

  @Autowired private IntentSpecificationSubscriptionRepository subscriptionRepository;

  @Autowired private WebhookDeliveryOutboxRepository outboxRepository;

  @Test
  void flywayCreatesSubscriptionAndOutboxTables() {
    Integer subscriptionCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTENT_SPECIFICATION_SUBSCRIPTION'",
            Integer.class);
    Integer outboxCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'WEBHOOK_DELIVERY_OUTBOX'",
            Integer.class);
    Integer auditCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'ID_MS_AUDIT'",
            Integer.class);

    assertThat(subscriptionCount).isEqualTo(1);
    assertThat(outboxCount).isEqualTo(1);
    assertThat(auditCount).isEqualTo(1);
  }

  @Test
  void flywayLeavesNoDeletionHoldTable() {
    Integer specificationCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTENT_SPECIFICATION'",
            Integer.class);
    Integer deletionHoldCount =
        jdbcTemplate.queryForObject(
            "select count(*) from INFORMATION_SCHEMA.TABLES where upper(TABLE_NAME) = 'INTENT_SPECIFICATION_DELETION_HOLD'",
            Integer.class);

    // The migrations ran (an earlier table is present), so a missing hold table is not vacuous.
    assertThat(specificationCount).isEqualTo(1);
    assertThat(deletionHoldCount).isZero();
  }

  @Test
  void subscriptionOwnerColumnExistsIsNullableAndUnbounded() {
    Map<String, Object> column =
        jdbcTemplate.queryForMap(
            "select IS_NULLABLE, CHARACTER_MAXIMUM_LENGTH from INFORMATION_SCHEMA.COLUMNS"
                + " where upper(TABLE_NAME) = 'INTENT_SPECIFICATION_SUBSCRIPTION'"
                + " and upper(COLUMN_NAME) = 'OWNER_IDENTITY'");

    assertThat(column.get("IS_NULLABLE")).isEqualTo("YES");
    assertThat(((Number) column.get("CHARACTER_MAXIMUM_LENGTH")).longValue())
        .as("owner_identity is unbounded (a valid sub may exceed 255 characters)")
        .isGreaterThan(255L);
  }

  @Test
  void subscriptionOwnerAcceptsMoreThan255CharactersAndNullAndComparesExactCase() {
    String longOwner = "o".repeat(400);
    insertSubscription("sub-owner-long", longOwner);
    insertSubscription("sub-owner-upper", "Alice");
    insertSubscription("sub-owner-lower", "alice");
    insertSubscription("sub-owner-null", null);
    try {
      assertThat(
              jdbcTemplate.queryForObject(
                  "select owner_identity from intent_specification_subscription"
                      + " where subscription_id = 'sub-owner-long'",
                  String.class))
          .isEqualTo(longOwner);
      assertThat(
              jdbcTemplate.queryForList(
                  "select subscription_id from intent_specification_subscription"
                      + " where owner_identity = ?",
                  String.class,
                  "Alice"))
          .containsExactly("sub-owner-upper");
      assertThat(
              jdbcTemplate.queryForList(
                  "select subscription_id from intent_specification_subscription"
                      + " where owner_identity = ?",
                  String.class,
                  "alice"))
          .containsExactly("sub-owner-lower");
      assertThat(
              jdbcTemplate.queryForList(
                  "select subscription_id from intent_specification_subscription"
                      + " where owner_identity is null and subscription_id = 'sub-owner-null'",
                  String.class))
          .containsExactly("sub-owner-null");
    } finally {
      jdbcTemplate.update(
          "delete from intent_specification_subscription where subscription_id like 'sub-owner-%'");
    }
  }

  private void insertSubscription(String subscriptionId, String owner) {
    jdbcTemplate.update(
        "insert into intent_specification_subscription (record_id, subscription_id, callback_url,"
            + " query_expression, etag, resource_body, created_at, updated_at, owner_identity)"
            + " values (?, ?, 'https://consumer.example.com/l', '', 'subscription-x', '{}',"
            + " current_timestamp, current_timestamp, ?)",
        UUID.randomUUID().toString(),
        subscriptionId,
        owner);
  }

  @Test
  void repositoryPersistsSubscriptionMetadataAndDefaults() {
    IntentSpecificationSubscriptionRecord record =
        new IntentSpecificationSubscriptionRecord(
            "sub-001",
            "https://consumer.example.com/listener/intentSpecification/events",
            "eventType=IntentSpecificationStatusChangeEvent",
            null,
            "{\"id\":\"sub-001\"}");

    IntentSpecificationSubscriptionRecord saved = subscriptionRepository.save(record);

    assertThat(saved.getRecordId()).isNotBlank();
    assertThat(saved.getCreatedAt()).isNotNull();
    assertThat(saved.getUpdatedAt()).isNotNull();
    assertThat(saved.getEtag()).isEqualTo("subscription-sub-001");

    IntentSpecificationSubscriptionRecord loaded =
        subscriptionRepository.findBySubscriptionId("sub-001").orElseThrow();

    assertThat(loaded.getCallbackUrl())
        .isEqualTo("https://consumer.example.com/listener/intentSpecification/events");
    assertThat(loaded.getQueryExpression())
        .isEqualTo("eventType=IntentSpecificationStatusChangeEvent");
    assertThat(loaded.getDeletedAt()).isNull();
  }

  @Test
  void repositoryPersistsWebhookOutboxPayloadAndStatus() {
    WebhookDeliveryOutboxRecord record =
        new WebhookDeliveryOutboxRecord(
            "sub-001",
            "evt-001",
            "IntentSpecificationStatusChangeEvent",
            "https://consumer.example.com/listener/intentSpecification/events",
            "corr-001",
            "{\"eventType\":\"IntentSpecificationStatusChangeEvent\"}");

    WebhookDeliveryOutboxRecord saved = outboxRepository.save(record);

    assertThat(saved.getRecordId()).isNotBlank();
    assertThat(saved.getDeliveryStatus()).isEqualTo(WebhookDeliveryStatus.PENDING);
    assertThat(saved.getAttemptCount()).isZero();

    WebhookDeliveryOutboxRecord loaded =
        outboxRepository.findById(saved.getRecordId()).orElseThrow();

    assertThat(loaded.getEventId()).isEqualTo("evt-001");
    assertThat(loaded.getEventType()).isEqualTo("IntentSpecificationStatusChangeEvent");
    assertThat(loaded.getCorrelationId()).isEqualTo("corr-001");
    assertThat(loaded.getPayloadBody()).contains("IntentSpecificationStatusChangeEvent");
  }
}
