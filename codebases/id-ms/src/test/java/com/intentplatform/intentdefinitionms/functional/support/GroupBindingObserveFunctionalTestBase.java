package com.intentplatform.intentdefinitionms.functional.support;

import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures;
import com.intentplatform.intentdefinitionms.authorization.support.GroupAuthorizationFixtures.Fixture;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The application started with the {@code mode-observe} rules (two groups bound to different keys,
 * as in {@link GroupBindingEnforceFunctionalTestBase}), the read cache on a fake Redis, the
 * failure-injection doubles and the repository probe. Test classes that extend it share one
 * application context.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "intent.external.redis.enabled=true",
      "intent.external.redis.host=127.0.0.1",
      "intent.external.redis.namespace=intent",
      "intent.external.redis.connect-timeout=500ms",
      "intent.external.redis.command-timeout=200ms"
    })
@Import({GroupFailureInjection.Config.class, GroupRepositoryProbe.Config.class})
public abstract class GroupBindingObserveFunctionalTestBase extends GroupBindingFunctionalTestBase {

  /** The rules file this base starts the application with. */
  public static final Fixture FIXTURE = Fixture.OBSERVE;

  private static final FakeRedisServer REDIS = FakeRedisServer.start();

  @DynamicPropertySource
  static void rulesFileAndRedis(DynamicPropertyRegistry registry) {
    GroupAuthorizationFixtures.registerRulesPath(registry, FIXTURE);
    registry.add("intent.external.redis.port", REDIS::port);
  }

  @Override
  protected FakeRedisServer redis() {
    return REDIS;
  }
}
