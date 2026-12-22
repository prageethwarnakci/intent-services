package com.intentplatform.intentintelligencems.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "intent.external")
public record ExternalDependencyProperties(
    Postgres postgres, Redis redis, Kafka kafka, AwsSecretsManager awsSecretsManager) {

  public ExternalDependencyProperties {
    postgres =
        postgres == null
            ? new Postgres(false, "localhost", 5432, "intent", "intent", "public")
            : postgres;
    redis = redis == null ? new Redis(false, "localhost", 6379, "intent") : redis;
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

  public record Redis(boolean enabled, String host, int port, String namespace) {}

  public record Kafka(boolean enabled, String bootstrapServers, String topicPrefix) {}

  public record AwsSecretsManager(boolean enabled, String region, String secretPrefix) {}
}
