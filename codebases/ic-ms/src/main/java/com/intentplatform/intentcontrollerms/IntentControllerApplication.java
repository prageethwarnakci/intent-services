package com.intentplatform.intentcontrollerms;

import com.intentplatform.intentcontrollerms.authorization.GroupAuthorizationProperties;
import com.intentplatform.intentcontrollerms.client.IdMsClientProperties;
import com.intentplatform.intentcontrollerms.config.HttpRequestLimitProperties;
import com.intentplatform.intentcontrollerms.config.HubDeliveryProperties;
import com.intentplatform.intentcontrollerms.config.ReadCacheProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@EnableConfigurationProperties({
  GroupAuthorizationProperties.class,
  IdMsClientProperties.class,
  HubDeliveryProperties.class,
  HttpRequestLimitProperties.class,
  ReadCacheProperties.class
})
@SpringBootApplication(exclude = {DataRedisAutoConfiguration.class})
public class IntentControllerApplication {

  public static void main(String[] args) {
    SpringApplication.run(IntentControllerApplication.class, args);
  }
}
