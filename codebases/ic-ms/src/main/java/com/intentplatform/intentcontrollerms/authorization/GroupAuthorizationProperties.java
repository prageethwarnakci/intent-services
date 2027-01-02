package com.intentplatform.intentcontrollerms.authorization;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Properties under {@code intent.authorization.group}.
 *
 * <ul>
 *   <li>{@code rulesPath} ({@code intent.authorization.group.rules-path}, environment variable
 *       {@code INTENT_AUTHORIZATION_GROUP_RULES_PATH}): the mounted rules file; {@code null} when
 *       unset.
 * </ul>
 *
 * <p>There is no peer-identity source to configure: a platform entry names its one ServiceAccount
 * in the rules file itself.
 */
@ConfigurationProperties(prefix = "intent.authorization.group")
public record GroupAuthorizationProperties(String rulesPath) {}
