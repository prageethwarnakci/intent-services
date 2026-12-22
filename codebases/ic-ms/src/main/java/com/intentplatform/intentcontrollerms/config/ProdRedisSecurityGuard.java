package com.intentplatform.intentcontrollerms.config;

import java.util.Arrays;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * ADR-019 rules 12, 15 and 16: a deployed cache is a cluster reached over TLS by one named user
 * with a password. The messages name the property only, never a value.
 */
@Configuration(proxyBeanMethods = false)
@Profile("prod")
public class ProdRedisSecurityGuard implements InitializingBean {

  private final ExternalDependencyProperties.Redis redis;

  public ProdRedisSecurityGuard(ExternalDependencyProperties externalDependencies) {
    this.redis = externalDependencies.redis();
  }

  @Override
  public void afterPropertiesSet() {
    if (!redis.enabled()) {
      return;
    }
    boolean hasNode =
        Arrays.stream(redis.clusterNodes().split(",")).anyMatch(node -> !node.isBlank());
    if (!hasNode) {
      throw refuse("intent.external.redis.cluster-nodes", "must list at least one host:port");
    }
    if (!redis.sslEnabled()) {
      throw refuse("intent.external.redis.ssl-enabled", "must be true");
    }
    if (isBlank(redis.username())) {
      throw refuse("intent.external.redis.username", "must not be blank");
    }
    if (isBlank(redis.password())) {
      throw refuse("intent.external.redis.password", "must not be blank");
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static IllegalStateException refuse(String property, String requirement) {
    return new IllegalStateException(
        property
            + " "
            + requirement
            + " when the 'prod' profile is active: the shared cache must be a TLS cluster with a"
            + " named user.");
  }
}
