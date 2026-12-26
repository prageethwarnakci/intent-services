package com.intentplatform.intentintelligencems.config;

import com.intentplatform.intentintelligencems.resolution.ConsumedSequenceRepository;
import com.intentplatform.intentintelligencems.resolution.ResolutionStateRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Switches the II MS database on. The data source exists only when {@code
 * intent.external.postgres.enabled} is {@code true}; Flyway, {@code JdbcClient} and the transaction
 * manager follow from it, so a service with the database off starts without any of them.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "intent.external.postgres.enabled", havingValue = "true")
@EnableConfigurationProperties(DataSourceProperties.class)
public class PersistenceConfiguration {

  @Bean
  @ConfigurationProperties("spring.datasource.hikari")
  HikariDataSource dataSource(DataSourceProperties properties) {
    return properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
  }

  @Bean
  ConsumedSequenceRepository consumedSequenceRepository(JdbcClient jdbc) {
    return new ConsumedSequenceRepository(jdbc);
  }

  @Bean
  ResolutionStateRepository resolutionStateRepository(
      JdbcClient jdbc,
      PlatformTransactionManager transactionManager,
      ConsumedSequenceRepository consumedSequences) {
    return new ResolutionStateRepository(jdbc, transactionManager, consumedSequences);
  }
}
