package com.intentplatform.intentdefinitionms.authorization;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Start-up wiring of the group rules file (ADR-021 sections 6.2 and 13.1). It reads the file once
 * and registers the one {@link GroupPolicy} the instance holds for its life, the policy-version
 * metric, the {@link GroupAuthorizationStatus} and the start-up log. Nothing reloads the file.
 *
 * <ul>
 *   <li>A platform entry whose {@code peerIdentities} does not list exactly one ServiceAccount name
 *       stops start-up ({@link GroupRulesLoader}): the one name identifies the calling service.
 *   <li>A rules path that is set and cannot be read, or a file that is invalid, stops start-up in
 *       every profile, naming {@value #RULES_PATH_PROPERTY} or the defect.
 *   <li>An unset path outside {@code prod} means mode {@code off}; in {@code prod} {@link
 *       ProdGroupRulesPathGuard} refuses to start.
 * </ul>
 *
 * <p>The group-context filter decides each request with the policy, as the mode says; the start-up
 * log names the mode and the policy version.
 */
@Configuration(proxyBeanMethods = false)
@Import(ProdGroupRulesPathGuard.class)
public class GroupAuthorizationConfiguration {

  static final String RULES_PATH_PROPERTY = "intent.authorization.group.rules-path";

  private static final Logger log = LoggerFactory.getLogger(GroupAuthorizationConfiguration.class);

  @Bean
  GroupPolicy groupPolicy(GroupAuthorizationProperties properties) {
    String path = properties.rulesPath();
    if (path == null || path.isBlank()) {
      GroupPolicy policy = GroupRulesLoader.withoutRulesFile();
      log.info("No group rules file is configured ({} is unset): mode off.", RULES_PATH_PROPERTY);
      return policy;
    }

    GroupPolicy policy = load(path);
    log.info(
        "Loaded the group rules file {}: mode {}, unconfiguredDefault {}, sha256 {} (the policy"
            + " version).",
        GroupRulesLoader.printable(path, GroupRulesLoader.MAX_SCALAR_LENGTH),
        policy.mode().name().toLowerCase(Locale.ROOT),
        policy.unconfiguredDefault().name().toLowerCase(Locale.ROOT).replace('_', '-'),
        policy.policyVersion());
    return policy;
  }

  @Bean
  GroupAuthorizationStatus groupAuthorizationStatus(
      GroupAuthorizationProperties properties, GroupPolicy policy) {
    String path = properties.rulesPath();
    return new GroupAuthorizationStatus(policy, path != null && !path.isBlank());
  }

  @Bean
  GroupPolicyMetrics groupPolicyMetrics(MeterRegistry meterRegistry, GroupPolicy policy) {
    return new GroupPolicyMetrics(meterRegistry, policy);
  }

  private static GroupPolicy load(String path) {
    try {
      return GroupRulesLoader.load(Path.of(path));
    } catch (InvalidPathException e) {
      // Not chained: the message of an InvalidPathException holds the raw path.
      throw new InvalidGroupRulesException(
          RULES_PATH_PROPERTY
              + " is not a usable path: "
              + GroupRulesLoader.printable(e.getReason(), GroupRulesLoader.MAX_SCALAR_LENGTH));
    } catch (InvalidGroupRulesException e) {
      throw new InvalidGroupRulesException(
          "The group rules file named by " + RULES_PATH_PROPERTY + " is refused: " + e.getMessage(),
          e);
    }
  }
}
