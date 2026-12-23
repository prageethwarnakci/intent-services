package com.intentplatform.intentdefinitionms.functional.support;

import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_ONE;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.KEY_OF_GROUP_TWO;
import static com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.UNCONFIGURED_GROUP;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.intentplatform.intentdefinitionms.persistence.IdMsAuditRecord;
import com.intentplatform.intentdefinitionms.persistence.IntentSpecificationRecord;
import com.intentplatform.intentdefinitionms.persistence.WebhookDeliveryOutboxRepository;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;

/**
 * Shared base of the binding functional tests (OpenSpec change {@code
 * id-ms-group-authorization-phase-2-observe}, tasks 2.8 to 2.12 and 2.16): the tokens, the
 * specifications a test needs to exist, a snapshot of a reply field by field, the structured
 * decision line of a request, and the fake Redis and repository probe a mode base wires in.
 *
 * <p>Specifications are seeded through the API by a group that has no entry. Under {@code
 * coarse-only} such a group meets no binding, so a test can put a row of any key in the shared
 * database without the group under test having to own the key, and the same helper works in every
 * mode. Names are chosen by the test, because the shared database holds the rows of every other
 * test and a list is told apart by its exact {@code name}.
 */
public abstract class GroupBindingFunctionalTestBase extends GroupFunctionalTestBase {

  /** The token {@code sub} of the callers of the binding tests. */
  public static final String CALLER = "binding-caller";

  @Autowired protected WebhookDeliveryOutboxRepository outboxRepository;

  /** The fake Redis the application of this subclass uses, or {@code null} when it has none. */
  protected FakeRedisServer redis() {
    return null;
  }

  @BeforeEach
  void resetBindingSupport() {
    if (redis() != null) {
      redis().reset();
    }
    GroupRepositoryProbe.reset();
    GroupFailureInjection.disarm();
  }

  @AfterEach
  void disarmBindingSupport() {
    GroupRepositoryProbe.reset();
    GroupFailureInjection.disarm();
  }

  protected static String busops() {
    return GroupTestTokens.withRoles(List.of("busops"), CALLER);
  }

  protected static String devops() {
    return GroupTestTokens.withRoles(List.of("devops"), CALLER);
  }

  /** The token of a caller of {@code group}: {@code busops} for {@code g1}, else {@code devops}. */
  protected static String tokenFor(String group) {
    return GROUP_ONE.equals(group) ? busops() : devops();
  }

  // ---- the routes that answer 428 before they read the row -------------------------------------

  /**
   * The routes that answer {@code 428} before they read the row when there is no {@code If-Match}:
   * draft {@code PUT}, draft {@code PATCH}, draft delete and retire (without activation). Each is
   * requested by a group of the {@code mode-*} fixtures, whose own key is the one it is bound to
   * and whose hidden key is the other group's.
   */
  public enum EarlyRoute {
    REPLACE_DRAFT(GROUP_ONE, false, HttpMethod.PUT, "/draft/{draftId}"),
    PATCH_DRAFT(GROUP_ONE, false, HttpMethod.PATCH, "/draft/{draftId}"),
    DELETE_DRAFT(GROUP_TWO, false, HttpMethod.DELETE, "/draft/{draftId}"),
    RETIRE(GROUP_TWO, true, HttpMethod.DELETE, "/{specId}");

    public final String group;
    public final boolean activeRow;
    public final HttpMethod method;
    public final String template;

    EarlyRoute(String group, boolean activeRow, HttpMethod method, String template) {
      this.group = group;
      this.activeRow = activeRow;
      this.method = method;
      this.template = template;
    }

    public String ownKey() {
      return GROUP_ONE.equals(group) ? KEY_OF_GROUP_ONE : KEY_OF_GROUP_TWO;
    }

    public String hiddenKey() {
      return GROUP_ONE.equals(group) ? KEY_OF_GROUP_TWO : KEY_OF_GROUP_ONE;
    }

    /** The JSON body of the request for a row of {@code key}, or {@code null} when it has none. */
    public String body(String key) {
      return switch (this) {
        case REPLACE_DRAFT -> "{\"specKey\": \"" + key + "\", \"name\": \"Replaced\"}";
        case PATCH_DRAFT -> "{\"name\": \"Patched\"}";
        default -> null;
      };
    }
  }

  /** A row of {@code key} in the shape the route acts on: an active version or a draft. */
  protected Seeded seedFor(EarlyRoute early, String key) {
    String name = markerName("early");
    return early.activeRow ? seedActive(key, name) : seedDraft(key, name);
  }

  /**
   * The request of the route for a row of {@code key}: the group's token and no {@code If-Match}.
   */
  protected Request earlyRequest(EarlyRoute early, String key) {
    Request request = Request.with(tokenFor(early.group)).group(early.group);
    String body = early.body(key);
    if (body != null) {
      request.body(body);
    }
    return request;
  }

  protected Reply sendEarly(EarlyRoute early, Request request, String specId, String draftId) {
    return send(
        early.method,
        SPEC_BASE + early.template.replace("{draftId}", draftId).replace("{specId}", specId),
        request);
  }

  // ---- the activation routes that answer 428 after the activation-scope lock --------------------

  /**
   * An activation {@code PUT} or {@code PATCH} of a draft (the request names {@code lifecycleStatus
   * ACTIVE}), requested by {@code g2} ({@code devops}) with no {@code If-Match}. Today it takes the
   * activation-scope lock and then answers {@code 428}, so under {@code off} it makes that one
   * locking call and no plain one. Under {@code observe} the scope lock stays first (the old order)
   * and the plain read of the key comes after it and before the {@code 428}: the read takes no
   * lock, and nothing runs after it, so a database error in it cannot abort a later statement
   * (design D, "Existing rows"). Under {@code enforce} the read comes before the scope lock.
   */
  public enum ActivationRoute {
    ACTIVATE_BY_PUT(HttpMethod.PUT),
    ACTIVATE_BY_PATCH(HttpMethod.PATCH);

    public final HttpMethod method;

    ActivationRoute(HttpMethod method) {
      this.method = method;
    }

    public String ownKey() {
      return KEY_OF_GROUP_TWO;
    }

    public String hiddenKey() {
      return KEY_OF_GROUP_ONE;
    }

    /** The JSON body of the request for a row of {@code key}. */
    public String body(String key) {
      return this == ACTIVATE_BY_PUT ? activationBody(key) : "{\"lifecycleStatus\": \"ACTIVE\"}";
    }
  }

  /**
   * The request of the route for a row of {@code key}: {@code g2}'s token and no {@code If-Match}.
   */
  protected Request activationRequest(ActivationRoute route, String key) {
    return Request.with(devops()).group(GROUP_TWO).body(route.body(key));
  }

  protected Reply sendActivation(ActivationRoute route, Request request, String draftId) {
    return send(route.method, SPEC_BASE + "/draft/" + draftId, request);
  }

  /**
   * The answer to a write without {@code If-Match} that {@code off} gives and the other modes must
   * not change, field by field: the status, the whole error body, the content type, the language,
   * the platform-extension header, the cache control, the echoed correlation identifier, and none
   * of the validators and locations of an existing row. The body names no id and no time, so it is
   * compared as a whole. Used by an {@code off} test and an {@code observe} test, so the two modes
   * are held to one definition of "the same answer".
   */
  protected void assertTheExistingIfMatchRequiredAnswer(Reply reply) {
    Snapshot snapshot = snapshot(reply);
    assertThat(snapshot.status()).as(reply.shortBody()).isEqualTo(428);
    assertThat(json(reply))
        .as("the whole error body")
        .isEqualTo(
            readTree(
                """
                {"code": "PRECONDITION_REQUIRED",
                 "reason": "IF_MATCH_REQUIRED",
                 "message": "The If-Match header is required for this operation.",
                 "status": 428,
                 "referenceError": "https://ime.example.com.au/errors/PRECONDITION_REQUIRED",
                 "@type": "Error"}
                """));
    assertThat(snapshot.contentType()).startsWith("application/json");
    assertThat(snapshot.contentLanguage()).isEqualTo("en-AU");
    assertThat(snapshot.platformExtension()).isEqualTo("true");
    assertThat(snapshot.cacheControl()).isEqualTo("no-store");
    assertThat(snapshot.correlationEchoed()).as("the correlation identifier is echoed").isTrue();
    assertThat(snapshot.carriesNoValidator())
        .as("no ETag, Location, Content-Location or Last-Modified")
        .isTrue();
  }

  // ---- specifications a test needs to exist ----------------------------------------------------

  /**
   * A specification that no row holds: identifiers that were never issued, and a version no row
   * has.
   */
  protected static Seeded unknownRow() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    return new Seeded(
        null, "ispec-unknown-" + suffix, "id-draft-unknown-" + suffix, "1.1", null, null);
  }

  /** A specification as a test needs to name it: both of its identifiers, and its validators. */
  public record Seeded(
      String specKey,
      String specId,
      String draftId,
      String version,
      String draftEtag,
      String activeEtag) {}

  /**
   * A draft of {@code specKey} named {@code name}, created by a group with no entry. It carries the
   * fields of the activation profile, so that a {@code PATCH} that only names {@code
   * lifecycleStatus} can activate it.
   */
  protected Seeded seedDraft(String specKey, String name) {
    String createBody =
        "{\"specKey\": \""
            + specKey
            + "\", \"name\": \""
            + name
            + "\", \"specCharacteristic\": [{\"id\": \"context\", \"name\": \"context\"}],"
            + " \"expressionSpecification\": {\"expressionLanguage\": \"JSON-LD\","
            + " \"iri\": \"https://git.example.com/example/group/ime/intents/intent-definition-schemas/-/raw/box-migration-v2.0.0/box-migration/box-migration.v2.0.0.expression.schema.json\"},"
            + " \"targetEntitySchema\": {\"@schemaLocation\": \"https://ime.example.com/schema.json\","
            + " \"schemaHash\": \"sha256:abcdef\"}}";
    Reply created =
        post(SPEC_BASE, Request.with(devops()).group(UNCONFIGURED_GROUP).body(createBody));
    assertThat(created.status())
        .as("seed a draft of %s: %s", specKey, created.shortBody())
        .isEqualTo(201);
    JsonNode body = json(created);
    return new Seeded(
        specKey,
        body.path("id").asText(),
        body.path("draftId").asText(),
        null,
        created.header("ETag"),
        null);
  }

  /** An active specification of {@code specKey} named {@code name}, activated through the API. */
  protected Seeded seedActive(String specKey, String name) {
    Seeded draft = seedDraft(specKey, name);
    Reply activated =
        send(
            HttpMethod.PUT,
            SPEC_BASE + "/draft/" + draft.draftId(),
            Request.with(devops())
                .group(UNCONFIGURED_GROUP)
                .ifMatch(draft.draftEtag())
                .body(activationBody(specKey).replace("Group Test Spec", name)));
    assertThat(activated.status())
        .as("seed an active %s: %s", specKey, activated.shortBody())
        .isEqualTo(200);
    JsonNode body = json(activated);
    return new Seeded(
        specKey,
        body.path("id").asText(),
        draft.draftId(),
        body.path("version").asText(),
        draft.draftEtag(),
        activated.header("ETag"));
  }

  /** A fresh name for a test's rows, so a list can be told apart by its exact name. */
  protected String markerName(String prefix) {
    return uniqueKey(prefix);
  }

  // ---- a reply, field by field -----------------------------------------------------------------

  /** What a reply shows: the status, the body and the headers that must not tell two apart. */
  public record Snapshot(
      int status,
      String body,
      String contentType,
      String contentLanguage,
      String platformExtension,
      String cacheControl,
      boolean correlationEchoed,
      boolean hasEtag,
      boolean hasLocation,
      boolean hasContentLocation,
      boolean hasLastModified) {

    /** True when the reply carries none of the validators and locations of an existing row. */
    public boolean carriesNoValidator() {
      return !hasEtag && !hasLocation && !hasContentLocation && !hasLastModified;
    }
  }

  /** The snapshot of a reply, with each id the request named replaced in the body. */
  protected Snapshot snapshot(Reply reply, String... maskedIds) {
    String body = reply.body() == null ? "" : reply.body();
    for (String id : maskedIds) {
      body = body.replace(id, "{id}");
    }
    return new Snapshot(
        reply.status(),
        body,
        reply.header("Content-Type"),
        reply.header("Content-Language"),
        reply.header("X-Platform-Extension"),
        reply.header("Cache-Control"),
        reply.correlationId().equals(reply.header("X-Correlation-Id")),
        reply.header("ETag") != null,
        reply.header("Location") != null,
        reply.header("Content-Location") != null,
        reply.header("Last-Modified") != null);
  }

  // ---- the state of a row ----------------------------------------------------------------------

  /** What a write could change on a row. */
  public record RowState(String lifecycleStatus, String version, String etag, String body) {}

  protected RowState stateOfDraft(String draftId) {
    IntentSpecificationRecord row = recordRepository.findByDraftId(draftId).orElseThrow();
    return new RowState(
        String.valueOf(row.getLifecycleStatus()),
        row.getVersion(),
        row.getEtag(),
        row.getResourceBody());
  }

  // ---- the records and the log line of one request ---------------------------------------------

  /** The one audit row of the request, waiting a moment for a decision row written after it. */
  protected IdMsAuditRecord awaitOnlyRowFor(Reply reply) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(20))
        .untilAsserted(
            () ->
                assertThat(rowsFor(reply.correlationId()))
                    .as("audit rows of the request (status %s)", reply.status())
                    .isNotEmpty());
    return onlyRowFor(reply);
  }

  /** Every audit row of the request, waiting a moment for a decision row written after it. */
  protected List<IdMsAuditRecord> awaitRowsFor(Reply reply) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(20))
        .untilAsserted(
            () ->
                assertThat(rowsFor(reply.correlationId()))
                    .as("audit rows of the request (status %s)", reply.status())
                    .isNotEmpty());
    return rowsFor(reply.correlationId());
  }

  /** The structured decision line of the request as its {@code key=value} pairs. */
  protected Map<String, String> awaitDecisionPairs(Reply reply) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(20))
        .untilAsserted(
            () ->
                assertThat(decisionLinesOf(reply))
                    .as("the group decision line of the request (status %s)", reply.status())
                    .isNotEmpty());
    List<String> lines = decisionLinesOf(reply);
    assertThat(lines).as("one decision line per request: %s", lines).hasSize(1);
    Map<String, String> pairs = new LinkedHashMap<>();
    for (String token : lines.get(0).substring("group decision".length()).trim().split(" ")) {
      int equals = token.indexOf('=');
      if (equals > 0) {
        pairs.put(token.substring(0, equals), token.substring(equals + 1));
      }
    }
    return pairs;
  }

  private List<String> decisionLinesOf(Reply reply) {
    return logs.decisionLines(reply.correlationId()).stream()
        .filter(line -> line.startsWith("group decision"))
        .toList();
  }

  /**
   * An id that no row holds hides nothing (OpenSpec change {@code
   * id-ms-group-authorization-phase-2-observe}, capability {@code id-ms-group-audit}, scenario "An
   * id that no row holds"): the answer is {@code 404 INTENT_SPECIFICATION_NOT_FOUND}, the one
   * record is a {@code FAILURE} with decision {@code allow} (never a hide), the operation's own
   * reason and a null {@code spec_key}, and the decision line names no {@code specKey}.
   *
   * @param allow the decision of the mode: {@code ALLOW} under {@code enforce}, {@code
   *     OBSERVE_ALLOW} under {@code observe}
   */
  protected void assertAnIdNoRowHoldsIsAnAllowWithNoKey(
      Reply reply, String group, String allow, String policyVersion) {
    assertThat(reply.status()).as(reply.shortBody()).isEqualTo(404);
    assertThat(json(reply).path("reason").asText()).isEqualTo("INTENT_SPECIFICATION_NOT_FOUND");
    IdMsAuditRecord record = awaitOnlyRowFor(reply);
    check(record)
        .result("FAILURE")
        .decision(allow)
        .reason("INTENT_SPECIFICATION_NOT_FOUND")
        .grantSource("group")
        .group(group)
        .policyVersion(policyVersion);
    assertThat(record.getSpecKey()).as("nothing was evaluated, so no key").isNull();
    assertThat(awaitDecisionPairs(reply))
        .containsEntry("decision", allow)
        .containsEntry("reasonCode", "INTENT_SPECIFICATION_NOT_FOUND")
        .doesNotContainKey("specKey");
  }

  /** The keys of the list cache in the fake Redis. */
  protected List<String> listCacheKeys() {
    return redis().keysContaining("id-ms-list::");
  }

  /** The keys of the single-item cache in the fake Redis. */
  protected List<String> itemCacheKeys() {
    return redis().keysContaining("id-ms-single-resource::");
  }
}
