package com.intentplatform.intentcontrollerms.config;

import java.util.Set;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

/**
 * ADR-020: in production the profile is the single source of the PostgreSQL TLS settings, so the
 * JDBC URL must not carry a TLS parameter, which the driver would let override the profile.
 */
@Configuration(proxyBeanMethods = false)
@Profile("prod")
public class ProdDatasourceUrlGuard implements InitializingBean {

  private static final Set<String> TLS_PARAMETERS =
      Set.of("sslmode", "sslrootcert", "ssl", "sslfactory");

  private final Environment environment;

  public ProdDatasourceUrlGuard(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void afterPropertiesSet() {
    String url = environment.getProperty("spring.datasource.url");
    if (url == null) {
      return;
    }
    int queryStart = url.indexOf('?');
    if (queryStart < 0) {
      return;
    }
    for (String pair : url.substring(queryStart + 1).split("&")) {
      int equals = pair.indexOf('=');
      String name = equals < 0 ? pair : pair.substring(0, equals);
      if (TLS_PARAMETERS.contains(name)) {
        throw new IllegalStateException(
            "The datasource URL must not set the TLS parameter '"
                + name
                + "': the production profile sets TLS.");
      }
    }
  }
}
