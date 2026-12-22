package com.intentplatform.intentdefinitionms.authorization;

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
 * <p>The record binds nothing else, and Spring Boot ignores a property under the prefix that the
 * record does not declare, so a setting that an earlier release read and this one does not is
 * harmless.
 */
@ConfigurationProperties(prefix = "intent.authorization.group")
public record GroupAuthorizationProperties(String rulesPath) {}
