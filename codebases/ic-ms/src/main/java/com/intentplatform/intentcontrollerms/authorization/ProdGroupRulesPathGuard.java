package com.intentplatform.intentcontrollerms.authorization;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * ADR-021 section 6.2: a deployed pod always has the rules file mounted, so in production an unset
 * rules path means the mount was lost and the pod must fail closed instead of running with group
 * checks off. Outside production an unset path means {@code off}.
 */
@Configuration(proxyBeanMethods = false)
@Profile("prod")
public class ProdGroupRulesPathGuard implements InitializingBean {

  private final GroupAuthorizationProperties properties;

  public ProdGroupRulesPathGuard(GroupAuthorizationProperties properties) {
    this.properties = properties;
  }

  @Override
  public void afterPropertiesSet() {
    String path = properties.rulesPath();
    if (path == null || path.isBlank()) {
      throw new IllegalStateException(
          GroupAuthorizationConfiguration.RULES_PATH_PROPERTY
              + " must be set when the 'prod' profile is active: the group rules file is"
              + " mounted on every deployed pod.");
    }
  }
}
