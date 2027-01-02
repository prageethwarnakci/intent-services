package com.intentplatform.intentintelligencems.adapter.binding;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the configured domainCapability entries and validates them once at startup. A rejected
 * entry is reported, never thrown, so one bad entry cannot stop the service; its major track fails
 * closed at selection.
 */
@Configuration
@EnableConfigurationProperties(AdapterBindingProperties.class)
public class AdapterBindingConfiguration {

  private static final Logger LOG = LoggerFactory.getLogger(AdapterBindingConfiguration.class);

  @Bean
  AdapterBindingRegistry adapterBindingRegistry(AdapterBindingProperties properties) {
    AdapterBindingRegistry registry = new AdapterBindingRegistry(properties);
    registry
        .rejections()
        .forEach(
            rejection ->
                LOG.warn(
                    "Adapter binding rejected: specKey={} major={} rule={}",
                    rejection.specKey(),
                    rejection.major(),
                    rejection.rule()));
    return registry;
  }
}
