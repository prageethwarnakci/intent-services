package com.intentplatform.intentdefinitionms.functional.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The NaaS attributes that every create carries: a lower-case UUID version 4 {@code naasId} and the
 * whole {@code version} {@code v<MAJOR>.<MINOR>.<PATCH>}.
 *
 * <p>The fixtures of the suite keep one major track for each {@code specKey} (major 1). The {@code
 * naasId} is derived from the {@code specKey}, so two creates of one {@code specKey} join one track
 * and two {@code specKey} values never share one. The version is the next free patch of the track
 * ({@code v1.0.0}, {@code v1.0.1}, and so on). All test classes share one in-memory database, so
 * the next free version is remembered for the whole JVM and corrected from the answer of the
 * service when the database holds more or less than the memory says.
 *
 * <p>{@link CreateInterceptor} adds the two attributes to a create that sends neither, so a test
 * that only names a {@code specKey} and a name reaches the rules it was written for.
 */
public final class NaasFixtures {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CREATE_PATH = "/intentManagement/v5/intentSpecification";
  private static final int MAX_ATTEMPTS = 40;

  /** The major and the next patch number to try for each {@code specKey}. */
  private static final Map<String, int[]> NEXT = new ConcurrentHashMap<>();

  private static final Pattern NEXT_MAJOR = Pattern.compile("must be v(\\d+)\\.0\\.0");

  private NaasFixtures() {}

  /** The {@code naasId} of the major 1 track of {@code specKey}: the same value on every call. */
  public static String naasIdFor(String specKey) {
    return naasIdFor(specKey, 1);
  }

  /** The {@code naasId} of the track of {@code major} of {@code specKey}. */
  public static String naasIdFor(String specKey, int major) {
    String name = "naas-fixture:" + specKey.strip() + (major == 1 ? "" : "#" + major);
    String hex =
        UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    char variant = "89ab".charAt(Character.digit(hex.charAt(16), 16) & 3);
    return hex.substring(0, 8)
        + "-"
        + hex.substring(8, 12)
        + "-4"
        + hex.substring(13, 16)
        + "-"
        + variant
        + hex.substring(17, 20)
        + "-"
        + hex.substring(20, 32);
  }

  /** The version that the next create of {@code specKey} tries. */
  public static String nextVersion(String specKey) {
    int[] state = NEXT.getOrDefault(specKey.strip(), new int[] {1, 0});
    return "v" + state[0] + ".0." + state[1];
  }

  /** A create body with a name, the {@code naasId} and the next version of the track. */
  public static String createBody(String specKey, String name) {
    ObjectNode body = JSON.createObjectNode();
    body.put("specKey", specKey);
    body.put("name", name);
    int[] state = NEXT.getOrDefault(specKey.strip(), new int[] {1, 0});
    body.put("naasId", naasIdFor(specKey, state[0]));
    body.put("version", nextVersion(specKey));
    return body.toString();
  }

  private static final java.util.concurrent.atomic.AtomicLong SEEDED =
      new java.util.concurrent.atomic.AtomicLong(1_000_000);

  /**
   * The version of a row that a test inserts directly: the version given, or, when the test gives
   * none, a new one that no other row of the shared database holds. A definition always has a
   * version, and (id, version) is unique.
   */
  public static String orFreshVersion(String version) {
    return version != null ? version : "v1.0." + SEEDED.incrementAndGet();
  }

  /**
   * Sends a create of the {@code specKey} in {@code create} with its {@code naasId} and the next
   * version of its track, and sends it again with a corrected track or version when the service
   * says the version is held, does not fit the database, or the track is fully retired. Any other
   * answer is returned as it is.
   *
   * @param send sends the JSON text of a create and returns the reply
   * @param status the HTTP status of a reply
   * @param text the response body of a reply
   */
  public static <R> R createWithRetry(
      ObjectNode create,
      Function<String, R> send,
      ToIntFunction<R> status,
      Function<R, String> text) {
    String specKey = create.path("specKey").asText().strip();
    R last = null;
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      int[] state = NEXT.getOrDefault(specKey, new int[] {1, 0});
      create.put("naasId", naasIdFor(specKey, state[0]));
      create.put("version", "v" + state[0] + ".0." + state[1]);
      last = send.apply(create.toString());
      String answer = text.apply(last);
      if (status.applyAsInt(last) == 201) {
        NEXT.put(specKey, new int[] {state[0], state[1] + 1});
        return last;
      }
      Matcher nextMajor = NEXT_MAJOR.matcher(answer);
      if (answer.contains("\"VERSION_IN_USE\"")) {
        NEXT.put(specKey, new int[] {state[0], state[1] + 1});
      } else if (answer.contains("\"VERSION_INVALID\"") && nextMajor.find()) {
        // The database holds more majors of this specKey than the memory says: open the next.
        NEXT.put(specKey, new int[] {Integer.parseInt(nextMajor.group(1)), 0});
      } else if (answer.contains("\"VERSION_INVALID\"") && state[1] > 0) {
        NEXT.put(specKey, new int[] {state[0], 0});
      } else if (answer.contains("\"NAAS_ID_IN_USE\"") && answer.contains("fully retired")) {
        // An earlier test of the shared database retired the track: a restart is the next major.
        NEXT.put(specKey, new int[] {state[0] + 1, 0});
      } else {
        return last;
      }
    }
    return last;
  }

  /** A create of {@code specKey} named {@code name}, sent through {@code send} with a retry. */
  public static <R> R createWithRetry(
      String specKey,
      String name,
      Function<String, R> send,
      ToIntFunction<R> status,
      Function<R, String> text) {
    ObjectNode create = JSON.createObjectNode();
    create.put("specKey", specKey);
    create.put("name", name);
    return createWithRetry(create, send, status, text);
  }

  /**
   * The create body {@code createJson}, completed with a {@code naasId} and a version that fit what
   * the database holds for its {@code specKey}, for a test that cannot resend a request: the next
   * free version of the open track, or the first version of the next major when the track is fully
   * retired or there is none. A body that is not a JSON object with a {@code specKey}, or that
   * already has a {@code naasId} or a {@code version}, is returned as it is.
   */
  public static String completeCreate(JdbcTemplate jdbc, String createJson) {
    ObjectNode create;
    try {
      JsonNode node = JSON.readTree(createJson);
      if (!(node instanceof ObjectNode object)
          || !object.path("specKey").isTextual()
          || object.has("naasId")
          || object.has("version")) {
        return createJson;
      }
      create = object;
    } catch (IOException | RuntimeException e) {
      return createJson;
    }
    String specKey = create.path("specKey").asText().strip();
    var tracks =
        jdbc.queryForList(
            "select spec_id, naas_id, naas_major_version from naas_major_track"
                + " where spec_key = ? order by naas_major_version desc",
            specKey);
    int major = 1;
    String naasId = naasIdFor(specKey, 1);
    String version = "v1.0.0";
    if (!tracks.isEmpty()) {
      var highest = tracks.get(0);
      String specId = (String) highest.get("spec_id");
      major = ((java.math.BigDecimal) highest.get("naas_major_version")).intValueExact();
      Integer retired =
          jdbc.queryForObject(
              "select count(*) from intent_specification"
                  + " where spec_id = ? and lifecycle_status = 'RETIRED'",
              Integer.class,
              specId);
      Integer active =
          jdbc.queryForObject(
              "select count(*) from intent_specification"
                  + " where spec_id = ? and lifecycle_status = 'ACTIVE'",
              Integer.class,
              specId);
      if (retired > 0 && active == 0) {
        major = major + 1;
        naasId = naasIdFor(specKey, major);
        version = "v" + major + ".0.0";
      } else {
        naasId = (String) highest.get("naas_id");
        int patch = 0;
        while (jdbc.queryForObject(
                "select count(*) from intent_specification where spec_id = ? and version = ?",
                Integer.class,
                specId,
                "v" + major + ".0." + patch)
            > 0) {
          patch++;
        }
        version = "v" + major + ".0." + patch;
      }
    }
    create.put("naasId", naasId);
    create.put("version", version);
    return create.toString();
  }

  /**
   * Adds the {@code naasId} and the next version to a create that sends neither and names a {@code
   * specKey}; sends it again with another version when the service says the version is held, or
   * does not fit a track that is not in the database. Every other request and answer is passed
   * through as it is.
   */
  public static final class CreateInterceptor implements ClientHttpRequestInterceptor {

    private final JdbcTemplate jdbc;

    public CreateInterceptor(JdbcTemplate jdbc) {
      this.jdbc = jdbc;
    }

    @Override
    public ClientHttpResponse intercept(
        HttpRequest request, byte[] body, ClientHttpRequestExecution execution) throws IOException {
      ObjectNode create = asCreateWithoutNaas(request, body);
      if (create == null) {
        return execution.execute(request, body);
      }
      String completed;
      try {
        completed = completeCreate(jdbc, create.toString());
      } catch (RuntimeException e) {
        // The database cannot be asked (a test that breaks it on purpose): use the version that
        // the memory of the fixtures holds.
        completed = createBody(create.path("specKey").asText(), create.path("name").asText(null));
        ObjectNode fallback = (ObjectNode) JSON.readTree(completed);
        create.setAll(fallback);
        completed = create.toString();
      }
      byte[] bytes = completed.getBytes(StandardCharsets.UTF_8);
      request.getHeaders().setContentLength(bytes.length);
      return execution.execute(request, bytes);
    }

    private static ObjectNode asCreateWithoutNaas(HttpRequest request, byte[] body) {
      URI uri = request.getURI();
      if (!HttpMethod.POST.equals(request.getMethod())
          || !CREATE_PATH.equals(uri.getPath())
          || body == null
          || body.length == 0) {
        return null;
      }
      try {
        JsonNode node = JSON.readTree(body);
        if (node instanceof ObjectNode object
            && object.path("specKey").isTextual()
            && !object.has("naasId")
            && !object.has("version")) {
          return object;
        }
      } catch (IOException e) {
        // Not JSON: the test sends it on purpose, and it is passed through.
      }
      return null;
    }
  }
}
