package com.intentplatform.intentcontrollerms.functional.support;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.persistence.CallbackUrlValidator;
import com.intentplatform.intentcontrollerms.persistence.EventSubscriptionRecordRepository;
import java.net.InetAddress;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Shared fixtures for the D6 part 2 hub owner tests (ic-ms specification section 26.1, "Hub
 * subscription rule"; IC-AC-029). The owner is read and written through SQL on the {@value
 * #OWNER_COLUMN} column rather than through the entity, so these tests state the stored-owner
 * contract without fixing the entity's accessor names: the column is what the specification and the
 * migration promise.
 */
@SpringBootTest(
    properties = {
      "spring.datasource.url=jdbc:h2:mem:ichubowner;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration"
    })
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class HubOwnerTestSupport {

  /** The column the V7 migration adds to {@code event_subscription}: nullable, no default. */
  public static final String OWNER_COLUMN = "owner_identity";

  public static final String STRICT_HUB = "/intentManagement/v5/hub";
  public static final String DOMAIN_HUB = "/intentManagement/v5/intent/hub";

  public static final String CREATE_REQUEST =
      """
      {
        "callback": "https://ime.example.com/listener/intent/events",
        "query": "eventType=IntentCreateEvent",
        "@type": "EventSubscription"
      }
      """;

  /** The two route families. Only the domain family has a retrieve route. */
  public enum Family {
    STRICT(STRICT_HUB, "false", false),
    DOMAIN(DOMAIN_HUB, "true", true);

    public final String base;
    public final String createExtensionHeader;
    public final boolean hasRetrieve;

    Family(String base, String createExtensionHeader, boolean hasRetrieve) {
      this.base = base;
      this.createExtensionHeader = createExtensionHeader;
      this.hasRetrieve = hasRetrieve;
    }
  }

  public record Created(String id, String etag) {}

  @Autowired protected MockMvc mockMvc;
  @Autowired protected ObjectMapper objectMapper;
  @Autowired protected EventSubscriptionRecordRepository repository;
  @Autowired protected JdbcTemplate jdbc;

  @MockitoBean private CallbackUrlValidator.HostnameResolver hostnameResolver;

  @BeforeEach
  void stubCallbackHostnameResolution() throws Exception {
    when(hostnameResolver.resolve(anyString()))
        .thenAnswer(
            invocation -> {
              String hostname = invocation.getArgument(0);
              return "ime.example.com".equals(hostname)
                  ? new InetAddress[] {InetAddress.getByName("203.0.113.10")}
                  : InetAddress.getAllByName(hostname);
            });
  }

  protected static String unique(String prefix) {
    return prefix + "-" + UUID.randomUUID();
  }

  /** Creates a subscription as {@code token} and returns its id and ETag (asserts 201). */
  protected Created createAs(Family family, String token) throws Exception {
    MvcResult result = createRaw(family, token).andExpect(status().isCreated()).andReturn();
    return new Created(
        objectMapper.readTree(result.getResponse().getContentAsString()).path("id").asText(),
        result.getResponse().getHeader(HttpHeaders.ETAG));
  }

  protected org.springframework.test.web.servlet.ResultActions createRaw(
      Family family, String token) throws Exception {
    return mockMvc.perform(
        MockMvcRequestBuilders.post(family.base)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .content(CREATE_REQUEST));
  }

  protected MvcResult retrieve(String id, String token) throws Exception {
    return mockMvc
        .perform(
            MockMvcRequestBuilders.get(DOMAIN_HUB + "/" + id)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON))
        .andReturn();
  }

  protected MvcResult delete(Family family, String id, String ifMatch, String token)
      throws Exception {
    MockHttpServletRequestBuilder request =
        MockMvcRequestBuilders.request(HttpMethod.DELETE, family.base + "/" + id)
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .accept(MediaType.APPLICATION_JSON);
    if (ifMatch != null) {
      request.header(HttpHeaders.IF_MATCH, ifMatch);
    }
    return mockMvc.perform(request).andReturn();
  }

  protected boolean isActive(String id) {
    return repository
        .findBySubscriptionId(id)
        .filter(record -> record.getDeletedAt() == null)
        .isPresent();
  }

  /**
   * The stored owner of {@code id}: reads the V7 column directly (null when the column is null).
   */
  protected String storedOwner(String id) {
    List<String> owners =
        jdbc.query(
            "select " + OWNER_COLUMN + " from event_subscription where subscription_id = ?",
            (rs, row) -> rs.getString(1),
            id);
    if (owners.size() != 1) {
      throw new IllegalStateException("expected exactly one row for " + id + ": " + owners);
    }
    return owners.get(0);
  }

  /**
   * Inserts a subscription row exactly as one created before the owner migration would look: every
   * pre-existing column set, the owner column untouched (so null).
   */
  protected String insertLegacySubscription() {
    String id = unique("sub-legacy");
    Timestamp now = Timestamp.from(Instant.now());
    jdbc.update(
        "insert into event_subscription (record_id, subscription_id, callback_url,"
            + " query_expression, route_family, etag, created_at, updated_at, version)"
            + " values (?, ?, ?, ?, ?, ?, ?, ?, 0)",
        UUID.randomUUID().toString(),
        id,
        "https://ime.example.com/listener/intent/events",
        "eventType=IntentCreateEvent",
        "DOMAIN_INTENT_HUB",
        "subscription-" + id + "-v1",
        now,
        now);
    return id;
  }

  protected String legacyEtag(String id) {
    return "\"subscription-" + id + "-v1\"";
  }

  protected JsonNode json(MvcResult result) throws Exception {
    return objectMapper.readTree(result.getResponse().getContentAsString());
  }
}
