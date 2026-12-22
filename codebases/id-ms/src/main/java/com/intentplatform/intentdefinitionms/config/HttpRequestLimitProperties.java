package com.intentplatform.intentdefinitionms.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "intent.http")
public record HttpRequestLimitProperties(long maxRequestBytes) {

  public HttpRequestLimitProperties {
    if (maxRequestBytes <= 0) {
      maxRequestBytes = 1_048_576L;
    }
  }
}
