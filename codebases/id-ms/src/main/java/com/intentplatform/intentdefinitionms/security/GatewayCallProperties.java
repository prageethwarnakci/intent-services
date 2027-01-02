package com.intentplatform.intentdefinitionms.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The gateway identity setting, {@code INTENT_SECURITY_GATEWAY_IDENTITY} (property {@code
 * intent.security.gateway.identity}): the mesh identity of the gateway in front of ID MS (ID MS
 * Specification section 3.15, Gateway call). It is bound as text and checked by {@link
 * GatewayIdentity}; an unset value binds as {@code null}.
 */
@ConfigurationProperties(prefix = "intent.security.gateway")
public record GatewayCallProperties(String identity) {}
