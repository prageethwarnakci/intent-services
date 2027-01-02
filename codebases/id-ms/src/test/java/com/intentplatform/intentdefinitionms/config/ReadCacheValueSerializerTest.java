package com.intentplatform.intentdefinitionms.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;

/**
 * The cache value serializer is not the JDK one (ADR-019 decision 7: a corrupt cache entry degrades
 * safely to a miss; decision 8: the shared Redis is not an authorisation boundary): the cache
 * stores only JSON text, so a value is written as its UTF-8 bytes and read back as text, and bytes
 * that are a Java serialization stream are never turned into an object. No Redis is contacted.
 */
class ReadCacheValueSerializerTest {

  @Configuration
  @EnableConfigurationProperties({ExternalDependencyProperties.class, ReadCacheProperties.class})
  static class PropertiesConfiguration {}

  private static final List<String> CACHE_NAMES = List.of("id-ms-single-resource", "id-ms-list");

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(PropertiesConfiguration.class, ReadCacheConfiguration.class)
          .withPropertyValues(
              "spring.profiles.active=local",
              "intent.external.redis.enabled=true",
              "intent.external.redis.host=127.0.0.1",
              "intent.external.redis.port=6390");

  @Test
  @DisplayName("both caches write plain UTF-8 text and never a Java serialization stream")
  void bothCachesWritePlainTextNotJavaSerialization() {
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          RedisCacheManager manager = context.getBean(RedisCacheManager.class);
          for (String name : CACHE_NAMES) {
            RedisCacheConfiguration config = manager.getCacheConfigurations().get(name);
            assertThat(config).as("configuration of " + name).isNotNull();
            var pair = config.getValueSerializationPair();
            String json = "{\"body\":{\"id\":\"1\"}}";
            assertThat(pair.write(json).array())
                .as("bytes written for %s", name)
                .isEqualTo(json.getBytes(StandardCharsets.UTF_8));
            assertThat(pair.read(ByteBuffer.wrap(json.getBytes(StandardCharsets.UTF_8))))
                .as("value read for %s", name)
                .isEqualTo(json);
          }
        });
  }

  @Test
  @DisplayName("bytes of a Java serialization stream are not deserialised by either cache")
  void javaSerializationBytesAreNeverDeserialised() throws Exception {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
      out.writeObject(new ArrayList<>(List.of("harmless")));
    }
    byte[] stream = bytes.toByteArray();

    runner.run(
        context -> {
          RedisCacheManager manager = context.getBean(RedisCacheManager.class);
          for (String name : CACHE_NAMES) {
            var pair = manager.getCacheConfigurations().get(name).getValueSerializationPair();
            Object read;
            try {
              read = pair.read(ByteBuffer.wrap(stream));
            } catch (RuntimeException rejected) {
              read = null;
            }
            assertThat(read)
                .as("value read from Java-serialized bytes for %s", name)
                .isNotInstanceOf(ArrayList.class);
          }
        });
  }
}
