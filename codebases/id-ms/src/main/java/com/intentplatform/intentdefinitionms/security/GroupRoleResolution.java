package com.intentplatform.intentdefinitionms.security;

import com.intentplatform.intentdefinitionms.authorization.GroupReason;
import java.util.Set;

/**
 * The roles the group check derived for a request. {@code derivedRoles} holds lower-case names and
 * is {@code null} when none were derived; {@code grantSource} is {@code group}, {@code platform} or
 * {@code coarse-only}, or {@code null} when none applied; {@code denial} is the reason the request
 * is refused, or {@code null} when it is not.
 */
public record GroupRoleResolution(
    Set<String> derivedRoles, String grantSource, GroupReason denial) {}
