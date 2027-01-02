package com.intentplatform.intentdefinitionms;

import com.intentplatform.intentdefinitionms.authorization.GroupAuthorizationProperties;
import com.intentplatform.intentdefinitionms.config.AuditRetentionProperties;
import com.intentplatform.intentdefinitionms.config.ExpressionSchemaProperties;
import com.intentplatform.intentdefinitionms.config.HttpRequestLimitProperties;
import com.intentplatform.intentdefinitionms.config.HubDeliveryProperties;
import com.intentplatform.intentdefinitionms.config.ReadCacheProperties;
import com.intentplatform.intentdefinitionms.config.TrackLimitProperties;
import com.intentplatform.intentdefinitionms.config.WebhookDeliveryTimeoutProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@EnableConfigurationProperties({
  AuditRetentionProperties.class,
  ExpressionSchemaProperties.class,
  GroupAuthorizationProperties.class,
  HubDeliveryProperties.class,
  HttpRequestLimitProperties.class,
  ReadCacheProperties.class,
  TrackLimitProperties.class,
  WebhookDeliveryTimeoutProperties.class
})
@SpringBootApplication(exclude = {DataRedisAutoConfiguration.class})
public class IntentDefinitionApplication {

  public static void main(String[] args) {
    SpringApplication.run(IntentDefinitionApplication.class, args);
  }
}
