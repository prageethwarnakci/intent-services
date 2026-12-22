package com.intentplatform.intentassurancems;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

// DataSourceAutoConfiguration / HibernateJpaAutoConfiguration / DataRedisAutoConfiguration /
// KafkaAutoConfiguration excludes dropped: spring-boot-starter-data-jpa,
// spring-boot-starter-data-redis and spring-kafka are removed entirely (spring-boot-4-1-migration
// Task 5.4 / design.md D5 -- zero JPA/repository, Redis client or Kafka listener/template usage),
// so those autoconfigure modules are no longer on the classpath to exclude.
@SpringBootApplication
public class IntentAssuranceApplication {

  public static void main(String[] args) {
    SpringApplication.run(IntentAssuranceApplication.class, args);
  }
}
