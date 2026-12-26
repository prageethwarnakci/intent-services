package com.intentplatform.intentintelligencems;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;

// Boot 4.1.1 split Kafka autoconfiguration into its own org.springframework.boot:spring-boot-kafka
// module (KafkaAutoConfiguration is no longer part of spring-boot-autoconfigure) -- with
// spring-kafka removed per Task 4.4/design.md D5 (dead weight: no listener/template usage), there
// is nothing left to exclude here.
// The database is opt-in (PersistenceConfiguration). The JPA repositories exclusion keeps that data
// source from asking for an entityManagerFactory, which this service does not have.
@SpringBootApplication(
    exclude = {
      DataSourceAutoConfiguration.class,
      HibernateJpaAutoConfiguration.class,
      DataRedisAutoConfiguration.class,
      DataJpaRepositoriesAutoConfiguration.class,
    })
public class IntentIntelligenceApplication {

  public static void main(String[] args) {
    SpringApplication.run(IntentIntelligenceApplication.class, args);
  }
}
