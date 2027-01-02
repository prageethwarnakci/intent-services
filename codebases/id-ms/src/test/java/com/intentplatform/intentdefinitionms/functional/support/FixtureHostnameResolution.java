package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.persistence.CallbackUrlValidator;
import java.net.InetAddress;

/**
 * The callback hostname resolver of the hub functional tests. Their fixture callbacks use {@code
 * https://ime.example.com/...}, which the fail-closed DNS guard of {@link CallbackUrlValidator}
 * would otherwise resolve for real. Only that hostname resolves to a fixed public-looking address;
 * every other hostname goes to the platform resolver, so the validation still runs.
 *
 * <p>It is a plain stateless object, not a mock: the scheduled webhook relay of the cached context
 * may call it on its own thread at any time.
 *
 * <p>Test classes take it through {@code @TestBean(methodName = FACTORY_METHOD)} on a field named
 * {@code hostnameResolver}. The field name and factory method are part of the context cache key, so
 * keeping both the same lets those classes share one context.
 */
public final class FixtureHostnameResolution {

  public static final String FACTORY_METHOD =
      "com.intentplatform.intentdefinitionms.functional.support.FixtureHostnameResolution"
          + "#hostnameResolver";

  private FixtureHostnameResolution() {}

  static CallbackUrlValidator.HostnameResolver hostnameResolver() {
    return hostname ->
        "ime.example.com".equals(hostname)
            ? new InetAddress[] {InetAddress.getByName("203.0.113.10")}
            : InetAddress.getAllByName(hostname);
  }
}
