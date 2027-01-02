package com.intentplatform.intentdefinitionms.security;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.env.Environment;

/**
 * Stops start-up when the tier of token verification would be ambiguous (see {@link SecurityTier}).
 * Spring allows several active profiles, and the local-tier expression matches when any one of them
 * is {@code local}, {@code kind} or {@code default}: a process started with {@code prod,local}
 * would verify service tokens with the locally configured HS256 key, whose default is known, and
 * keep the normal decoder, where a deployed tier must accept ES256 only. So a local-tier profile
 * must be the only active profile; with any other, local-tier or not, the process fails closed and
 * names the profiles. A process with no profile runs under {@code default} alone and stays the
 * local tier; several deployed-tier profiles together stay a deployed tier. When no profile is
 * active the default profiles are checked the same way.
 *
 * <p>It is imported by {@link ServiceJwtDecoderConfiguration}, so every context that builds the
 * token decoders runs it, and it fails before the application serves a request.
 */
final class SecurityTierProfileGuard implements InitializingBean {

  private static final Set<String> LOCAL_TIER = Set.of("local", "kind", "default");

  private final Environment environment;

  SecurityTierProfileGuard(Environment environment) {
    this.environment = environment;
  }

  @Override
  public void afterPropertiesSet() {
    String[] active = environment.getActiveProfiles();
    check(active.length > 0 ? active : environment.getDefaultProfiles());
  }

  static void check(String[] profiles) {
    Set<String> names = new LinkedHashSet<>(Arrays.asList(profiles));
    if (names.size() > 1 && names.stream().anyMatch(LOCAL_TIER::contains)) {
      throw new IllegalStateException(
          "The profiles "
              + names
              + " cannot be active together: local, kind and default choose the local tier of"
              + " token verification (the locally configured HS256 key and the normal decoder),"
              + " and such a profile must be the only active profile. A deployed tier runs"
              + " without them.");
    }
  }
}
