package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.security.ServiceIssuerNames;
import java.util.Set;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * A seam that lists one service name (OpenSpec change {@code kms-signed-service-jwt}, slice S1).
 * The production seam reads the {@code peerIdentities} of the loaded platform entries, and a
 * {@code @SpringBootTest} with no rules file holds no platform entry, so nothing is listed there.
 * This seam lists {@link #LISTED_SERVICE}, so the service decoder tests can reach the service
 * decoder. Import {@link Config} into a {@code @SpringBootTest}.
 */
public final class ListedServiceIssuerNames {

  /** The one listed service name. */
  public static final String LISTED_SERVICE = "ic-ms";

  private ListedServiceIssuerNames() {}

  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    @Primary
    ServiceIssuerNames listedServiceIssuerNames() {
      return () -> Set.of(LISTED_SERVICE);
    }
  }
}
