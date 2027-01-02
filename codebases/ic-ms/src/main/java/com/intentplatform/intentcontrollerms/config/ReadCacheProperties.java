package com.intentplatform.intentcontrollerms.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "intent.cache")
public record ReadCacheProperties(long singleResourceTtlSeconds, long listTtlSeconds) {

  public ReadCacheProperties {
    singleResourceTtlSeconds = positiveOrDefault(singleResourceTtlSeconds, 300);
    listTtlSeconds = positiveOrDefault(listTtlSeconds, 60);
  }

  private static long positiveOrDefault(long value, long defaultValue) {
    return value > 0 ? value : defaultValue;
  }
}
