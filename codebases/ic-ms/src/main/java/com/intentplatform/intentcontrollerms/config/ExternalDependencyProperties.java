package com.intentplatform.intentcontrollerms.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "intent.external")
public record ExternalDependencyProperties(
    Postgres postgres, Redis redis, Kafka kafka, AwsSecretsManager awsSecretsManager) {

  public ExternalDependencyProperties {
    postgres =
        postgres == null
            ? new Postgres(false, "localhost", 5432, "intent", "intent", "public")
            : postgres;
    redis =
        redis == null
            ? new Redis(false, "localhost", 6379, "intent", null, null, "", false, null, null)
            : redis;
    kafka =
        kafka == null ? new Kafka(false, "localhost:9092", "t7.intent.management.events") : kafka;
    awsSecretsManager =
        awsSecretsManager == null
            ? new AwsSecretsManager(false, "ap-southeast-2", "intent/")
            : awsSecretsManager;
  }

  public boolean requiresExternalInfrastructure() {
    return postgres.enabled() || redis.enabled() || kafka.enabled() || awsSecretsManager.enabled();
  }

  public record Postgres(
      boolean enabled, String host, int port, String database, String username, String schema) {}

  /**
   * Redis client settings; the timeouts bound how long a cache call can wait on a slow Redis.
   * {@code clusterNodes} is a comma-separated {@code host:port} list; empty means a single node at
   * {@code host}:{@code port}. {@code sslEnabled}, {@code username} and {@code password} apply to
   * the deployed profiles, where the values come from the secrets path.
   */
  public record Redis(
      boolean enabled,
      String host,
      int port,
      String namespace,
      Duration connectTimeout,
      Duration commandTimeout,
      String clusterNodes,
      boolean sslEnabled,
      String username,
      String password) {

    @ConstructorBinding
    public Redis {
      connectTimeout = connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout;
      commandTimeout = commandTimeout == null ? Duration.ofSeconds(10) : commandTimeout;
      clusterNodes = clusterNodes == null ? "" : clusterNodes.trim();
    }

    public Redis(boolean enabled, String host, int port, String namespace) {
      this(enabled, host, port, namespace, null, null, "", false, null, null);
    }

    public Redis(
        boolean enabled,
        String host,
        int port,
        String namespace,
        Duration connectTimeout,
        Duration commandTimeout) {
      this(enabled, host, port, namespace, connectTimeout, commandTimeout, "", false, null, null);
    }

    public boolean clusterMode() {
      return !clusterNodes.isEmpty();
    }

    /** Never prints the password. */
    @Override
    public String toString() {
      return "Redis[enabled="
          + enabled
          + ", host="
          + host
          + ", port="
          + port
          + ", namespace="
          + namespace
          + ", clusterNodes="
          + clusterNodes
          + ", sslEnabled="
          + sslEnabled
          + ", username="
          + username
          + ", password=****]";
    }
  }

  public record Kafka(boolean enabled, String bootstrapServers, String topicPrefix) {}

  public record AwsSecretsManager(boolean enabled, String region, String secretPrefix) {}
}
