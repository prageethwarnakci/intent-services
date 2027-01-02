package com.intentplatform.intentdefinitionms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.intentplatform.intentdefinitionms.functional.support.FakeRedisServer;
import com.intentplatform.intentdefinitionms.functional.support.RedisCacheBreakerFunctionalTestBase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Redis read cache stores plain JSON text and never turns Java-serialized bytes into an object
 * (ADR-019 decision 7: a corrupt cache entry degrades safely to a miss; decision 8: the shared
 * Redis is not an authorisation boundary). A value planted under a cache key is a miss, is evicted,
 * and the GET is answered from the source; a value that is valid JSON but of the wrong shape is
 * handled the same way.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheCorruptPayloadFunctionalTest extends RedisCacheBreakerFunctionalTestBase {

  private static final String SINGLE_PREFIX = "id-ms-single-resource::";
  private static final String LIST_PREFIX = "id-ms-list::";

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  /** Set by {@link Tripwire#readObject}: true means Java deserialisation ran on cache input. */
  private static final AtomicBoolean DESERIALISED = new AtomicBoolean();

  @DynamicPropertySource
  static void redisPort(DynamicPropertyRegistry registry) {
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @AfterAll
  static void stopRedis() {
    REDIS.close();
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }

  /** A harmless serializable class that records whether Java deserialisation reached it. */
  static class Tripwire implements Serializable {
    private static final long serialVersionUID = 1L;

    private void readObject(ObjectInputStream in) throws IOException, ClassNotFoundException {
      in.defaultReadObject();
      DESERIALISED.set(true);
    }
  }

  // ---- stored form ------------------------------------------------------------------------------

  @Test
  @DisplayName("a single entry is stored as plain JSON text, not as a Java serialization stream")
  void singleEntryIsStoredAsPlainJsonText() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cp-store-s"));
    String key = cacheAnEntry(SINGLE_PREFIX, () -> getSpecification(specification.specId(), false));

    assertPlainJson(rawValue(key));
  }

  @Test
  @DisplayName("a list entry is stored as plain JSON text, not as a Java serialization stream")
  void listEntryIsStoredAsPlainJsonText() {
    createActiveSpecification(uniqueSpecKey("cp-store-l"));
    String key = cacheAnEntry(LIST_PREFIX, () -> listSpecifications(false));

    assertPlainJson(rawValue(key));
  }

  @Test
  @DisplayName("a single entry served from the cache has the same body as the one from the source")
  void singleEntryRoundTripsToTheSameBody() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cp-rt-s"));
    ResponseEntity<String> fromSource = getSpecification(specification.specId(), false);
    redis().resetCommandHistory();

    ResponseEntity<String> fromCache = getSpecification(specification.specId(), false);

    assertThat(fromCache.getStatusCode().value()).isEqualTo(200);
    assertThat(fromCache.getBody()).isEqualTo(fromSource.getBody());
    assertThat(redis().commandCount("SET")).as("a hit does not write the entry again").isZero();
  }

  @Test
  @DisplayName("a list served from the cache has the same body as the one from the source")
  void listEntryRoundTripsToTheSameBody() {
    createActiveSpecification(uniqueSpecKey("cp-rt-l"));
    ResponseEntity<String> fromSource = listSpecifications(false);
    redis().resetCommandHistory();

    ResponseEntity<String> fromCache = listSpecifications(false);

    assertThat(fromCache.getStatusCode().value()).isEqualTo(200);
    assertThat(fromCache.getBody()).isEqualTo(fromSource.getBody());
    assertThat(redis().commandCount("SET")).as("a hit does not write the entry again").isZero();
  }

  private static void assertPlainJson(byte[] stored) {
    assertThat(stored).as("stored bytes").isNotNull();
    assertThat(stored[0])
        .as("first byte is not the Java stream magic 0xAC")
        .isNotEqualTo((byte) 0xAC);
    assertThat(new String(stored, StandardCharsets.UTF_8))
        .as("the stored value is the JSON text itself")
        .startsWith("{");
  }

  // ---- planted Java-serialized values -----------------------------------------------------------

  @Test
  @DisplayName("a planted Java-serialized single value is a miss, evicted, never deserialised")
  void plantedJavaSerializedSingleValueIsNeverDeserialised() throws Exception {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cp-java-s"));
    String key = cacheAnEntry(SINGLE_PREFIX, () -> getSpecification(specification.specId(), false));
    DESERIALISED.set(false);
    plantBytes(key, javaSerialized(new Tripwire()));
    redis().resetCommandHistory();

    ResponseEntity<String> response = getSpecification(specification.specId(), false);

    assertThat(DESERIALISED).as("readObject ran on cache input").isFalse();
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(response.getBody()).contains(specification.specId());
    assertEvicted("the foreign entry");
  }

  @Test
  @DisplayName("a planted Java-serialized list value is a miss, evicted, never deserialised")
  void plantedJavaSerializedListValueIsNeverDeserialised() throws Exception {
    createActiveSpecification(uniqueSpecKey("cp-java-l"));
    String key = cacheAnEntry(LIST_PREFIX, () -> listSpecifications(false));
    DESERIALISED.set(false);
    plantBytes(key, javaSerialized(new Tripwire()));
    redis().resetCommandHistory();

    ResponseEntity<String> response = listSpecifications(false);

    assertThat(DESERIALISED).as("readObject ran on cache input").isFalse();
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(readTree(response.getBody()).isArray()).as("list from the source").isTrue();
    assertEvicted("the foreign entry");
  }

  @Test
  @DisplayName("a planted Java-serialized collection is a miss, evicted, for both caches")
  void plantedJavaSerializedCollectionIsAMissForBothCaches() throws Exception {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cp-java-c"));
    String single =
        cacheAnEntry(SINGLE_PREFIX, () -> getSpecification(specification.specId(), false));
    plantBytes(single, javaSerialized(new ArrayList<>(List.of("harmless"))));
    redis().resetCommandHistory();
    assertThat(getSpecification(specification.specId(), false).getStatusCode().value())
        .isEqualTo(200);
    assertEvicted("the foreign single entry");

    String list = cacheAnEntry(LIST_PREFIX, () -> listSpecifications(false));
    plantBytes(list, javaSerialized(new ArrayList<>(List.of("harmless"))));
    redis().resetCommandHistory();
    assertThat(listSpecifications(false).getStatusCode().value()).isEqualTo(200);
    assertEvicted("the foreign list entry");
  }

  // ---- valid JSON of the wrong shape ------------------------------------------------------------

  @Test
  @DisplayName("a single entry of the wrong shape is a miss, evicted, and the GET is 200")
  void wrongShapeSingleEntryIsAMissAndIsEvicted() {
    ActivatedSpecification specification = createActiveSpecification(uniqueSpecKey("cp-shape-s"));
    for (String badPayload : List.of("{}", "{\"body\":[]}", "{\"body\":\"text\"}")) {
      String key =
          cacheAnEntry(SINGLE_PREFIX, () -> getSpecification(specification.specId(), false));
      plantBytes(key, badPayload.getBytes(StandardCharsets.UTF_8));
      redis().resetCommandHistory();

      ResponseEntity<String> response = getSpecification(specification.specId(), false);

      assertThat(response.getStatusCode().value()).as("status for %s", badPayload).isEqualTo(200);
      assertThat(response.getBody())
          .as("the body comes from the source for %s", badPayload)
          .contains(specification.specId());
      assertEvicted("the corrupt entry " + badPayload);
    }
  }

  @Test
  @DisplayName("a list entry of the wrong shape is a miss, evicted, and the GET is 200")
  void wrongShapeListEntryIsAMissAndIsEvicted() {
    createActiveSpecification(uniqueSpecKey("cp-shape-l"));
    for (String badPayload : List.of("{}", "{\"body\":{}}", "{\"body\":\"text\"}")) {
      String key = cacheAnEntry(LIST_PREFIX, () -> listSpecifications(false));
      plantBytes(key, badPayload.getBytes(StandardCharsets.UTF_8));
      redis().resetCommandHistory();

      ResponseEntity<String> response = listSpecifications(false);

      assertThat(response.getStatusCode().value()).as("status for %s", badPayload).isEqualTo(200);
      assertThat(readTree(response.getBody()).isArray())
          .as("list from the source for %s", badPayload)
          .isTrue();
      assertEvicted("the corrupt entry " + badPayload);
    }
  }

  private void assertEvicted(String what) {
    assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
        .as("%s was evicted (commands: %s)", what, redis().dataCommandNames())
        .isGreaterThanOrEqualTo(1);
  }

  // ---- raw client -------------------------------------------------------------------------------

  private static byte[] javaSerialized(Object value) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(value);
    }
    return bytes.toByteArray();
  }

  private static void plantBytes(String key, byte[] value) {
    withConnection(
        connection -> connection.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), value));
  }

  private static byte[] rawValue(String key) {
    byte[][] holder = new byte[1][];
    withConnection(
        connection ->
            holder[0] = connection.stringCommands().get(key.getBytes(StandardCharsets.UTF_8)));
    return holder[0];
  }

  private static void withConnection(Consumer<RedisConnection> action) {
    LettuceConnectionFactory factory =
        new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", REDIS.port()));
    factory.afterPropertiesSet();
    try (RedisConnection connection = factory.getConnection()) {
      action.accept(connection);
    } finally {
      factory.destroy();
    }
  }
}
