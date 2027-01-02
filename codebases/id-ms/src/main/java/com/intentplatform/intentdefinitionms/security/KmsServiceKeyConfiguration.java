package com.intentplatform.intentdefinitionms.security;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.annotation.Profile;
import software.amazon.awssdk.services.kms.KmsClient;

/**
 * The key store of a deployed tier (see {@link SecurityTier}): a KMS client with the default Region
 * and credentials chain, and the two sources built on it. The local tier has none of them. The
 * beans are lazy, so a context that supplies its own sources (as a test does) never builds the
 * client; a deployed process always asks for both sources, through the cache and the
 * reconciliation.
 */
@Configuration(proxyBeanMethods = false)
@Profile(SecurityTier.DEPLOYED)
class KmsServiceKeyConfiguration {

  @Lazy
  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(KmsClient.class)
  KmsClient kmsClient() {
    return KmsClient.create();
  }

  @Lazy
  @Bean
  ServicePublicKeySource kmsServicePublicKeySource(KmsClient kmsClient) {
    return new KmsServicePublicKeySource(kmsClient);
  }

  @Lazy
  @Bean
  ServiceKeyAliasSource kmsServiceKeyAliasSource(KmsClient kmsClient) {
    return new KmsServiceKeyAliasSource(kmsClient);
  }
}
