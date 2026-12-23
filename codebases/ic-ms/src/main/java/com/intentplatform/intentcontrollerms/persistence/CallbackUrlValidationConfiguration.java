package com.intentplatform.intentcontrollerms.persistence;

import java.net.InetAddress;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the hostname resolver that {@link CallbackUrlValidator} uses to enforce its
 * private/local-address rule.
 *
 * <p>The default binding is the platform resolver ({@link InetAddress#getAllByName}), so runtime
 * behaviour is live DNS resolution and the validator stays fail-closed exactly as before. Declaring
 * it as a bean rather than a hardcoded lambda gives Spring-wired tests a seam: a test whose fixture
 * hostname need not exist in DNS can supply a deterministic resolver -- via {@code @MockitoBean} or
 * a {@code @Primary @Bean} in a {@code @TestConfiguration} -- instead of reaching the network.
 *
 * <p>The seam substitutes only the resolution step. Every rule the validator applies to the
 * resolved addresses still runs against whatever a substitute resolver returns, so a test cannot
 * accidentally bypass the SSRF/DNS-rebinding guard by using it.
 */
@Configuration
public class CallbackUrlValidationConfiguration {

  @Bean
  CallbackUrlValidator.HostnameResolver callbackHostnameResolver() {
    return InetAddress::getAllByName;
  }
}
