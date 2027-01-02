package com.intentplatform.intentdefinitionms.security;

import java.util.Set;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * The gateway identity and its start-up check (ID MS Specification section 3.15, Gateway call;
 * ID-AC-142). The setting is required outside the {@code local} development profile, so the {@code
 * kind} profile and every deployed tier stop start-up without it. A process with no profile, which
 * Spring runs under its {@code default} profile, counts as {@code local} here as it does for the
 * token decoders ({@link SecurityTier}; decision D5 of the OpenSpec change {@code
 * feat-1774-platform-binding-gateway-calls}). A set value is checked in every profile.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GatewayCallProperties.class)
class GatewayCallConfiguration {

  /** The profiles that may run without the setting, each only as the one active profile. */
  private static final Set<String> OPTIONAL_IN = Set.of("local", "default");

  @Bean
  GatewayIdentity gatewayIdentity(GatewayCallProperties properties, Environment environment) {
    return GatewayIdentity.of(properties.identity(), isRequired(environment));
  }

  /**
   * Required unless the one active profile is {@code local}, or no profile is active and the one
   * default profile is {@code default} or {@code local}. Any other set of profiles requires it.
   */
  static boolean isRequired(Environment environment) {
    String[] active = environment.getActiveProfiles();
    String[] profiles = active.length > 0 ? active : environment.getDefaultProfiles();
    return !(profiles.length == 1 && OPTIONAL_IN.contains(profiles[0]));
  }
}
