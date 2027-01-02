package com.intentplatform.intentcontrollerms.functional;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.intentplatform.intentcontrollerms.functional.support.FakeRedisServer;
import com.intentplatform.intentcontrollerms.functional.support.RedisCacheFunctionalTestBase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * RED for the code-review findings CR-002 and CR-003 on the Redis read cache (OpenSpec change
 * {@code cache-refresh-at-lifecycle}, ic-ms task 2.3; ADR-019 rule 7): a cached value that is valid
 * JSON but has the wrong shape is a miss, is evicted and never fails the GET (CR-002), and the
 * cache stores plain JSON text and never turns Java-serialized bytes into an object (CR-003).
 *
 * <p>A value of the wrong shape is planted through the application's own {@link CacheManager}, so
 * it goes through whatever value serializer the cache is configured with and reaches the read path
 * as the JSON text the service would have written. Raw bytes are planted with a plain Redis client.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "spring.datasource.url=jdbc:h2:mem:iccachecorrupt;MODE=PostgreSQL;DATABASE_TO_UPPER=false;DB_CLOSE_DELAY=-1",
      "spring.datasource.driver-class-name=org.h2.Driver",
      "spring.datasource.username=sa",
      "spring.datasource.password=",
      "spring.flyway.locations=classpath:db/migration",
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
class RedisCacheCorruptPayloadFunctionalTest extends RedisCacheFunctionalTestBase {

  private static final FakeRedisServer REDIS = FakeRedisServer.start();
  private static final ObjectMapper JSON = new ObjectMapper();

  /** Set by {@link Tripwire#readObject}: true means Java deserialisation ran on cache input. */
  private static final AtomicBoolean DESERIALISED = new AtomicBoolean();

  @Autowired private CacheManager cacheManager;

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

  // ---- CR-002: a well-formed JSON value of the wrong shape is a miss --------------------------

  @Test
  @DisplayName("CR-002: a single-intent entry of the wrong shape is a miss, evicted, GET is 200")
  void wrongShapeSingleEntryIsAMissAndIsEvicted() throws Exception {
    for (String badPayload : List.of("{}", "{\"body\":[]}", "{\"body\":\"text\"}")) {
      String id = seedIntent("INT-CP-S", "Alpha");
      get(INTENT_BASE + "/" + id);
      String cacheKey = "intent:" + id;
      assertThat(redis().keysContaining(SINGLE_KEYS + cacheKey)).hasSize(1);
      cacheManager.getCache(SINGLE_CACHE).put(cacheKey, badPayload);
      redis().resetCommandHistory();

      ResponseEntity<String> response = get(INTENT_BASE + "/" + id);

      assertThat(response.getStatusCode().value()).as("status for %s", badPayload).isEqualTo(200);
      assertThat(JSON.readTree(response.getBody()).path("name").asText())
          .as("the body comes from the source for %s", badPayload)
          .isEqualTo("Alpha");
      assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
          .as(
              "the corrupt entry %s was evicted (commands: %s)",
              badPayload, redis().dataCommandNames())
          .isGreaterThanOrEqualTo(1);
    }
  }

  @Test
  @DisplayName("CR-002: a list entry of the wrong shape is a miss, evicted, GET is 200")
  void wrongShapeListEntryIsAMissAndIsEvicted() throws Exception {
    seedIntent("INT-CP-L", "Bravo");
    for (String badPayload : List.of("{}", "{\"body\":{}}", "{\"body\":\"text\"}")) {
      get(INTENT_BASE);
      String redisKey = redis().keysContaining(LIST_KEYS).get(0);
      cacheManager.getCache(LIST_CACHE).put(redisKey.substring(LIST_KEYS.length()), badPayload);
      redis().resetCommandHistory();

      ResponseEntity<String> response = get(INTENT_BASE);

      assertThat(response.getStatusCode().value()).as("status for %s", badPayload).isEqualTo(200);
      assertThat(JSON.readTree(response.getBody()).isArray()).isTrue();
      assertThat(response.getBody())
          .as("list from the source for %s", badPayload)
          .contains("Bravo");
      assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
          .as(
              "the corrupt entry %s was evicted (commands: %s)",
              badPayload, redis().dataCommandNames())
          .isGreaterThanOrEqualTo(1);
    }
  }

  // ---- CR-003: no Java serialization on cache input ---------------------------------------------

  @Test
  @DisplayName("CR-003: an entry is stored as plain JSON text, not as a Java serialization stream")
  void entriesAreStoredAsPlainJsonText() {
    String id = seedIntent("INT-CP-J", "Charlie");
    get(INTENT_BASE + "/" + id);

    byte[] stored = rawValue(redis().keysContaining(SINGLE_KEYS + "intent:" + id).get(0));

    assertThat(stored).as("stored bytes").isNotNull();
    assertThat(new String(stored, java.nio.charset.StandardCharsets.UTF_8))
        .as("the stored value is the JSON text itself")
        .startsWith("{\"body\":");
    assertThat(stored[0])
        .as("first byte is not the Java stream magic 0xAC")
        .isNotEqualTo((byte) 0xAC);
  }

  @Test
  @DisplayName("CR-003: a planted Java-serialized value is a miss, evicted, and never deserialised")
  void plantedJavaSerializedValueIsNeverDeserialised() throws Exception {
    String id = seedIntent("INT-CP-T", "Delta");
    get(INTENT_BASE + "/" + id);
    String redisKey = redis().keysContaining(SINGLE_KEYS + "intent:" + id).get(0);
    DESERIALISED.set(false);
    plantBytes(redisKey, javaSerialized(new Tripwire()));
    redis().resetCommandHistory();

    ResponseEntity<String> response = get(INTENT_BASE + "/" + id);

    assertThat(DESERIALISED).as("readObject ran on cache input").isFalse();
    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(JSON.readTree(response.getBody()).path("name").asText()).isEqualTo("Delta");
    assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
        .as("the foreign entry was evicted (commands: %s)", redis().dataCommandNames())
        .isGreaterThanOrEqualTo(1);
  }

  @Test
  @DisplayName("CR-003: a planted Java-serialized list value is a miss, evicted, GET is 200")
  void plantedJavaSerializedListValueIsAMissAndIsEvicted() throws Exception {
    seedIntent("INT-CP-A", "Echo");
    get(INTENT_BASE);
    String redisKey = redis().keysContaining(LIST_KEYS).get(0);
    plantBytes(redisKey, javaSerialized(new ArrayList<>(List.of("harmless"))));
    redis().resetCommandHistory();

    ResponseEntity<String> response = get(INTENT_BASE);

    assertThat(response.getStatusCode().value()).isEqualTo(200);
    assertThat(response.getBody()).contains("Echo");
    assertThat(redis().commandCount("DEL") + redis().commandCount("UNLINK"))
        .as("the foreign entry was evicted (commands: %s)", redis().dataCommandNames())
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

  private void plantBytes(String key, byte[] value) {
    withConnection(
        connection ->
            connection
                .stringCommands()
                .set(key.getBytes(java.nio.charset.StandardCharsets.UTF_8), value));
  }

  private byte[] rawValue(String key) {
    byte[][] holder = new byte[1][];
    withConnection(
        connection ->
            holder[0] =
                connection
                    .stringCommands()
                    .get(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    return holder[0];
  }

  private void withConnection(java.util.function.Consumer<RedisConnection> action) {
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
