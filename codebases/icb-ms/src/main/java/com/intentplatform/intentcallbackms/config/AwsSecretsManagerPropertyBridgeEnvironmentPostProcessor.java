package com.intentplatform.intentcallbackms.config;

import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * ADR-012 (SEC-07): bridges this service's own {@code intent.external.aws-secrets-manager.*} config
 * record into Spring Cloud AWS's own properties, per the mapping table in {@code
 * sdd/profiles/java-springboot/security.md}'s SEC-07 section:
 *
 * <ul>
 *   <li>{@code enabled} -&gt; {@code spring.cloud.aws.secretsmanager.enabled}, which the starter's
 *       {@code SecretsManagerAutoConfiguration} otherwise defaults to {@code true} ({@code
 *       matchIfMissing = true}) -- without this bridge, merely having the starter on the classpath
 *       would auto-configure a live {@code SecretsManagerClient} regardless of this service's own
 *       flag.
 *   <li>{@code region} -&gt; {@code spring.cloud.aws.region.static} -- the starter's {@code
 *       SecretsManagerClient} bean is created eagerly whenever {@code enabled=true}, and
 *       construction itself (not any live secret retrieval) fails without a resolvable AWS region.
 * </ul>
 *
 * Neither bridge triggers live secret retrieval: that requires a separate {@code
 * spring.config.import: aws-secretsmanager:...} entry, which this bridge does not add.
 *
 * <p>Implemented as an {@link EnvironmentPostProcessor} (ordered to run after config data is
 * loaded) rather than an {@code application.yml} placeholder to match the established cross-service
 * precedent (id-ms, ic-ms, ia-ms) and to guarantee the property is set before auto-configuration
 * conditions are evaluated, independent of which config file wins on a given classpath.
 */
public class AwsSecretsManagerPropertyBridgeEnvironmentPostProcessor
    implements EnvironmentPostProcessor, Ordered {

  private static final String INTENT_ENABLED_FLAG = "intent.external.aws-secrets-manager.enabled";
  private static final String INTENT_REGION = "intent.external.aws-secrets-manager.region";
  private static final String SPRING_CLOUD_AWS_ENABLED = "spring.cloud.aws.secretsmanager.enabled";
  private static final String SPRING_CLOUD_AWS_REGION = "spring.cloud.aws.region.static";
  private static final String DEFAULT_REGION = "ap-southeast-2";

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    boolean enabled = environment.getProperty(INTENT_ENABLED_FLAG, Boolean.class, Boolean.FALSE);
    String region = environment.getProperty(INTENT_REGION, DEFAULT_REGION);
    Map<String, Object> bridged = new HashMap<>();
    bridged.put(SPRING_CLOUD_AWS_ENABLED, enabled);
    bridged.put(SPRING_CLOUD_AWS_REGION, region);
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("sec-07-aws-secrets-manager-property-bridge", bridged));
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }
}
