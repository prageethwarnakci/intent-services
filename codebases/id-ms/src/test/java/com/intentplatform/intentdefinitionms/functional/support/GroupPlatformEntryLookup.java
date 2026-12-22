package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.authorization.GroupPolicy;
import com.intentplatform.intentdefinitionms.security.GroupEntryLookup;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * A group entry lookup that holds one {@code platform} entry besides the policy's own entries
 * (OpenSpec change {@code id-ms-group-authorization-phase-2-observe}, hardening pass of issue 652).
 * A rules file can also hold a platform entry, but this lookup places one directly so its tests do
 * not depend on the loader. Its {@code peerIdentities} names no caller of these tests, so every one
 * of them is unbound. The role resolver on its own still fails closed for a platform entry; the
 * service token binding is checked outside it. Import {@link Config} into a
 * {@code @SpringBootTest}.
 */
public final class GroupPlatformEntryLookup {

  /** The group id whose entry is a platform entry. */
  public static final String PLATFORM_GROUP = "pf1";

  /**
   * The platform entry: it holds {@code busops}, so a grant would let a {@code busops} caller in.
   */
  public static GroupPolicy.Entry platformEntry() {
    return new GroupPolicy.Entry(
        PLATFORM_GROUP,
        Set.of(GroupPolicy.Role.BUSOPS),
        List.of("*"),
        List.of(),
        true,
        List.of("peer-a"));
  }

  private GroupPlatformEntryLookup() {}

  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    @Primary
    GroupEntryLookup platformEntryLookup(GroupPolicy policy) {
      return receivedGroupId ->
          PLATFORM_GROUP.equals(receivedGroupId)
              ? Optional.of(platformEntry())
              : policy.resolve(receivedGroupId);
    }
  }
}
