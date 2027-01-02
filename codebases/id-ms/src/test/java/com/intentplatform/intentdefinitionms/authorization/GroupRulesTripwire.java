package com.intentplatform.intentdefinitionms.authorization;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A public class with a public constructor that counts its instances. A YAML document that names it
 * by a global tag instantiates it if, and only if, the loader builds application types from the
 * file; {@link GroupRulesLoaderParserSafetyTest} proves the count stays at zero.
 */
public class GroupRulesTripwire {

  static final AtomicInteger INSTANCES = new AtomicInteger();

  public GroupRulesTripwire() {
    INSTANCES.incrementAndGet();
  }
}
